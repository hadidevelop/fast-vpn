// Package sshtun carries connections through an SSH server (direct-tcpip),
// reached directly, behind an HTTP payload, inside TLS with a chosen SNI,
// or after a WebSocket upgrade.
package sshtun

import (
	"context"
	"crypto/sha256"
	"crypto/tls"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/crypto/ssh"
)

// Transports.
const (
	Direct    = "direct"
	HTTP      = "http"
	TLS       = "tls"
	WebSocket = "ws"
)

// Options are the user's SSH settings.
type Options struct {
	Host       string `json:"host"`
	Port       int    `json:"port"`
	User       string `json:"user"`
	Password   string `json:"password"`
	PrivateKey string `json:"private_key,omitempty"`
	// Transport is direct, http, tls or ws.
	Transport string `json:"transport"`
	// ProxyHost and ProxyPort: connect there instead (a front or proxy).
	ProxyHost string `json:"proxy_host,omitempty"`
	ProxyPort int    `json:"proxy_port,omitempty"`
	SNI       string `json:"sni,omitempty"`
	// Payload is sent before SSH (http and ws, and tls when set).
	Payload string `json:"payload,omitempty"`
	// HostKey is the server key's SHA256 fingerprint; empty takes any.
	HostKey string `json:"host_key,omitempty"`
	// Dial, when set, carries the connection through another hop (a chain).
	Dial func(ctx context.Context, target string) (net.Conn, error) `json:"-"`
}

// Configured reports whether the options can connect.
func (o Options) Configured() bool {
	return o.Host != "" && o.Port > 0 && o.User != "" && (o.Password != "" || o.PrivateKey != "")
}

// DefaultPayload is the payload for a transport when the user gave none.
func DefaultPayload(transport string) string {
	switch transport {
	case HTTP:
		return "CONNECT [host_port] HTTP/1.1[crlf]Host: [host][crlf][crlf]"
	case WebSocket:
		return "GET / HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf]Sec-WebSocket-Key: [ws_key][crlf]Sec-WebSocket-Version: 13[crlf][crlf]"
	}
	return ""
}

// Expand fills a payload's placeholders.
func Expand(payload string, o Options) string {
	host := o.Host
	if o.SNI != "" && o.Transport != Direct {
		host = o.SNI
	}
	key := make([]byte, 16)
	for i := range key {
		key[i] = byte(time.Now().UnixNano() >> (i % 8))
	}
	r := strings.NewReplacer(
		"[crlf]", "\r\n", "[CRLF]", "\r\n", "[cr]", "\r", "[lf]", "\n", "\\r", "\r", "\\n", "\n",
		"[host_port]", net.JoinHostPort(o.Host, strconv.Itoa(o.Port)),
		"[host]", host, "[port]", strconv.Itoa(o.Port), "[sni]", o.SNI,
		"[ua]", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36",
		"[ws_key]", base64.StdEncoding.EncodeToString(key),
	)
	return r.Replace(payload)
}

// readHead reads one HTTP response head (or skips at most limit bytes).
func readHead(c net.Conn) (string, error) {
	// One byte at a time: what follows the head is the server's SSH.
	var head strings.Builder
	one := make([]byte, 1)
	for head.Len() < 16384 {
		if _, err := io.ReadFull(c, one); err != nil {
			return head.String(), err
		}
		head.WriteByte(one[0])
		if strings.HasSuffix(head.String(), "\r\n\r\n") {
			return head.String(), nil
		}
	}
	return head.String(), errors.New("the server's answer to the payload is too long")
}

// open makes the stream SSH runs on.
func open(ctx context.Context, o Options) (net.Conn, error) {
	addr := net.JoinHostPort(o.Host, strconv.Itoa(o.Port))
	if o.ProxyHost != "" && o.ProxyPort > 0 {
		addr = net.JoinHostPort(o.ProxyHost, strconv.Itoa(o.ProxyPort))
	}
	var c net.Conn
	var err error
	if o.Dial != nil {
		c, err = o.Dial(ctx, addr)
	} else {
		d := net.Dialer{Timeout: 15 * time.Second, KeepAlive: 30 * time.Second}
		c, err = d.DialContext(ctx, "tcp", addr)
	}
	if err != nil {
		return nil, err
	}
	if dl, ok := ctx.Deadline(); ok {
		_ = c.SetDeadline(dl)
	}
	payload := o.Payload
	switch o.Transport {
	case "", Direct:
		_ = c.SetDeadline(time.Time{})
		return c, nil
	case TLS:
		sni := o.SNI
		if sni == "" {
			sni = o.Host
		}
		tc := tls.Client(c, &tls.Config{ServerName: sni, InsecureSkipVerify: true, MinVersion: tls.VersionTLS12})
		if err := tc.HandshakeContext(ctx); err != nil {
			_ = c.Close()
			return nil, fmt.Errorf("TLS: %w", err)
		}
		c = tc
	case HTTP, WebSocket:
		if strings.TrimSpace(payload) == "" {
			payload = DefaultPayload(o.Transport)
		}
	default:
		_ = c.Close()
		return nil, fmt.Errorf("unknown SSH transport %q", o.Transport)
	}
	if strings.TrimSpace(payload) != "" {
		if _, err := io.WriteString(c, Expand(payload, o)); err != nil {
			_ = c.Close()
			return nil, err
		}
		head, err := readHead(c)
		if err != nil {
			_ = c.Close()
			return nil, fmt.Errorf("payload: %w", err)
		}
		// Some fronts answer an error page and still pass the stream on;
		// only a refusal of the connection itself stops here.
		if strings.HasPrefix(head, "HTTP/") {
			code := strings.Fields(head)
			if len(code) > 1 && (code[1] == "403" || code[1] == "407") {
				_ = c.Close()
				return nil, fmt.Errorf("payload: the front answered %s", code[1])
			}
		}
	}
	_ = c.SetDeadline(time.Time{})
	return c, nil
}

// Fingerprint is the form of HostKey.
func Fingerprint(k ssh.PublicKey) string {
	sum := sha256.Sum256(k.Marshal())
	return "SHA256:" + base64.RawStdEncoding.EncodeToString(sum[:])
}

// Client is one SSH connection.
type Client struct {
	mu   sync.Mutex
	c    *ssh.Client
	key  string
	done chan struct{}
}

// Connect opens the SSH connection.
func (cl *Client) Connect(ctx context.Context, o Options) error {
	cl.Close()
	if !o.Configured() {
		return errors.New("SSH is not set up")
	}
	var auths []ssh.AuthMethod
	if o.PrivateKey != "" {
		signer, err := ssh.ParsePrivateKey([]byte(o.PrivateKey))
		if err != nil {
			return fmt.Errorf("the private key: %w", err)
		}
		auths = append(auths, ssh.PublicKeys(signer))
	}
	if o.Password != "" {
		auths = append(auths, ssh.Password(o.Password), ssh.KeyboardInteractive(func(_, _ string, qs []string, _ []bool) ([]string, error) {
			out := make([]string, len(qs))
			for i := range out {
				out[i] = o.Password
			}
			return out, nil
		}))
	}
	var seen string
	cfg := &ssh.ClientConfig{
		User: o.User,
		Auth: auths,
		HostKeyCallback: func(_ string, _ net.Addr, k ssh.PublicKey) error {
			seen = Fingerprint(k)
			if o.HostKey != "" && !strings.EqualFold(strings.TrimSpace(o.HostKey), seen) {
				return fmt.Errorf("the server's key %s is not the one set", seen)
			}
			return nil
		},
		Timeout: 20 * time.Second,
	}
	raw, err := open(ctx, o)
	if err != nil {
		return err
	}
	if dl, ok := ctx.Deadline(); ok {
		_ = raw.SetDeadline(dl)
	}
	sc, chans, reqs, err := ssh.NewClientConn(raw, net.JoinHostPort(o.Host, strconv.Itoa(o.Port)), cfg)
	if err != nil {
		_ = raw.Close()
		return fmt.Errorf("SSH: %w", err)
	}
	_ = raw.SetDeadline(time.Time{})
	c := ssh.NewClient(sc, chans, reqs)
	done := make(chan struct{})
	go func() {
		_ = c.Wait()
		close(done)
	}()
	go func() {
		t := time.NewTicker(20 * time.Second)
		defer t.Stop()
		for {
			select {
			case <-done:
				return
			case <-t.C:
				if _, _, err := c.SendRequest("keepalive@openssh.com", true, nil); err != nil {
					_ = c.Close()
					return
				}
			}
		}
	}()
	cl.mu.Lock()
	cl.c, cl.key, cl.done = c, seen, done
	cl.mu.Unlock()
	return nil
}

// HostKey is the fingerprint of the connected server's key.
func (cl *Client) HostKey() string {
	cl.mu.Lock()
	defer cl.mu.Unlock()
	return cl.key
}

// Dial opens a connection to target through the server.
func (cl *Client) Dial(ctx context.Context, target string) (net.Conn, error) {
	cl.mu.Lock()
	c, done := cl.c, cl.done
	cl.mu.Unlock()
	if c == nil {
		return nil, errors.New("SSH is not connected")
	}
	select {
	case <-done:
		return nil, errors.New("the SSH connection ended")
	default:
	}
	type res struct {
		c   net.Conn
		err error
	}
	ch := make(chan res, 1)
	go func() {
		conn, err := c.Dial("tcp", target)
		ch <- res{conn, err}
	}()
	select {
	case r := <-ch:
		return r.c, r.err
	case <-ctx.Done():
		go func() {
			if r := <-ch; r.c != nil {
				_ = r.c.Close()
			}
		}()
		return nil, ctx.Err()
	}
}

// Close ends the connection.
func (cl *Client) Close() {
	cl.mu.Lock()
	c := cl.c
	cl.c = nil
	cl.mu.Unlock()
	if c != nil {
		_ = c.Close()
	}
}
