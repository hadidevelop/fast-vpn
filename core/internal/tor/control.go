package tor

import (
	"bufio"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"strconv"
	"strings"
	"sync"
	"time"
)

// control is a minimal client of tor's control protocol: enough to log in
// with the cookie, read the bootstrap state and the SOCKS port, and stop.
type control struct {
	mu sync.Mutex
	c  net.Conn
	r  *bufio.Reader
}

func dialControl(addr string, cookie []byte) (*control, error) {
	c, err := net.DialTimeout("tcp", addr, 5*time.Second)
	if err != nil {
		return nil, err
	}
	ctl := &control{c: c, r: bufio.NewReader(c)}
	if _, err := ctl.cmd("AUTHENTICATE " + hex.EncodeToString(cookie)); err != nil {
		_ = c.Close()
		return nil, fmt.Errorf("tor control login: %w", err)
	}
	return ctl, nil
}

// cmd sends one command and returns the reply lines (without the status
// code), or the error tor answered.
func (ctl *control) cmd(line string) ([]string, error) {
	ctl.mu.Lock()
	defer ctl.mu.Unlock()
	_ = ctl.c.SetDeadline(time.Now().Add(10 * time.Second))
	if _, err := fmt.Fprintf(ctl.c, "%s\r\n", line); err != nil {
		return nil, err
	}
	var out []string
	for {
		l, err := ctl.r.ReadString('\n')
		if err != nil {
			return nil, err
		}
		l = strings.TrimRight(l, "\r\n")
		if len(l) < 4 {
			return nil, errors.New("tor control: short reply")
		}
		code, sep, text := l[:3], l[3], l[4:]
		if code != "250" {
			// Asynchronous events (650) are not asked for; anything else
			// is an error.
			if code == "650" {
				continue
			}
			return nil, fmt.Errorf("tor: %s %s", code, text)
		}
		switch sep {
		case ' ':
			return append(out, text), nil
		case '-':
			out = append(out, text)
		case '+':
			// A data block, ended by a line with a single dot.
			out = append(out, text)
			for {
				d, err := ctl.r.ReadString('\n')
				if err != nil {
					return nil, err
				}
				d = strings.TrimRight(d, "\r\n")
				if d == "." {
					break
				}
				out = append(out, d)
			}
		}
	}
}

// getInfo reads one GETINFO key.
func (ctl *control) getInfo(key string) (string, error) {
	lines, err := ctl.cmd("GETINFO " + key)
	if err != nil {
		return "", err
	}
	for _, l := range lines {
		if v, ok := strings.CutPrefix(l, key+"="); ok {
			return strings.Trim(v, "\""), nil
		}
	}
	return "", fmt.Errorf("tor: no %s", key)
}

// bootstrap reads the bootstrap progress (0-100) and its summary.
func (ctl *control) bootstrap() (int, string, error) {
	v, err := ctl.getInfo("status/bootstrap-phase")
	if err != nil {
		return 0, "", err
	}
	p, s := parseBootstrap(v)
	return p, s, nil
}

// parseBootstrap reads "NOTICE BOOTSTRAP PROGRESS=45 TAG=... SUMMARY="..."".
func parseBootstrap(v string) (int, string) {
	progress := 0
	summary := ""
	for _, f := range splitQuoted(v) {
		k, val, _ := strings.Cut(f, "=")
		switch k {
		case "PROGRESS":
			progress, _ = strconv.Atoi(val)
		case "SUMMARY":
			summary = strings.Trim(val, "\"")
		}
	}
	return progress, summary
}

// splitQuoted splits on spaces outside double quotes.
func splitQuoted(s string) []string {
	var out []string
	var cur strings.Builder
	quoted := false
	for _, r := range s {
		switch {
		case r == '"':
			quoted = !quoted
			cur.WriteRune(r)
		case r == ' ' && !quoted:
			if cur.Len() > 0 {
				out = append(out, cur.String())
				cur.Reset()
			}
		default:
			cur.WriteRune(r)
		}
	}
	if cur.Len() > 0 {
		out = append(out, cur.String())
	}
	return out
}

// socksAddr is tor's SOCKS listener.
func (ctl *control) socksAddr() (string, error) {
	v, err := ctl.getInfo("net/listeners/socks")
	if err != nil {
		return "", err
	}
	f := strings.Fields(v)
	if len(f) == 0 {
		return "", errors.New("tor has no SOCKS listener")
	}
	return strings.Trim(f[0], "\""), nil
}

func (ctl *control) close() { _ = ctl.c.Close() }
