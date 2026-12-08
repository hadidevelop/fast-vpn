package tor

import (
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"sync"
	"time"

	pt "gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/goptlib"
	"gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/lyrebird/transports/base"
	"gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/lyrebird/transports/meeklite"
	"gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/lyrebird/transports/obfs4"
	"gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/lyrebird/transports/snowflake"
	"gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/lyrebird/transports/webtunnel"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
)

// ExtraDial is a transport of the core's own (dnstt): it opens a stream to
// the bridge with the bridge line's arguments.
type ExtraDial func(target string, args pt.Args) (net.Conn, error)

// ptServer serves each transport tor uses on a loopback SOCKS port, the
// way a managed pluggable transport would (tor's ClientTransportPlugin
// "socks5 addr" form).
type ptServer struct {
	mu   sync.Mutex
	lns  []net.Listener
	wg   sync.WaitGroup
	addr map[string]string
}

func transportFor(name string) base.Transport {
	switch name {
	case Obfs4:
		return new(obfs4.Transport)
	case Meek:
		return new(meeklite.Transport)
	case Snowflake:
		return new(snowflake.Transport)
	case WebTunnel:
		return webtunnel.Transport
	}
	return nil
}

// startPT listens for each transport and returns the server.
func startPT(stateDir string, names []string, extra map[string]ExtraDial) (*ptServer, error) {
	s := &ptServer{addr: map[string]string{}}
	for _, name := range names {
		if _, done := s.addr[name]; done {
			continue
		}
		ln, err := pt.ListenSocks("tcp", "127.0.0.1:0")
		if err != nil {
			s.close()
			return nil, err
		}
		if d, ok := extra[name]; ok {
			s.serve(ln, name, func(target string, args pt.Args) (net.Conn, error) { return d(target, args) })
		} else {
			t := transportFor(name)
			if t == nil {
				_ = ln.Close()
				s.close()
				return nil, fmt.Errorf("transport %s is not built in", name)
			}
			dir := filepath.Join(stateDir, "pt_state", name)
			_ = os.MkdirAll(dir, 0o700)
			f, err := t.ClientFactory(dir)
			if err != nil {
				_ = ln.Close()
				s.close()
				return nil, err
			}
			s.serve(ln, name, func(target string, args pt.Args) (net.Conn, error) {
				parsed, err := f.ParseArgs(&args)
				if err != nil {
					return nil, err
				}
				return f.Dial("tcp", target, (&net.Dialer{Timeout: 20 * time.Second}).Dial, parsed)
			})
		}
		s.addr[name] = ln.Addr().String()
	}
	return s, nil
}

func (s *ptServer) serve(ln *pt.SocksListener, name string, dial func(string, pt.Args) (net.Conn, error)) {
	s.mu.Lock()
	s.lns = append(s.lns, ln)
	s.mu.Unlock()
	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		for {
			c, err := ln.AcceptSocks()
			if err != nil {
				if errors.Is(err, net.ErrClosed) {
					return
				}
				var ne net.Error
				if errors.As(err, &ne) && ne.Timeout() {
					continue
				}
				// A bad handshake from one client; keep serving.
				if c == nil {
					time.Sleep(10 * time.Millisecond)
				}
				continue
			}
			go func() {
				defer c.Close()
				remote, err := dial(c.Req.Target, c.Req.Args)
				if err != nil {
					logx.Debug("tor: %s dial failed err=%s", name, logx.Err(err))
					_ = c.Reject()
					return
				}
				defer remote.Close()
				if err := c.Grant(nil); err != nil {
					return
				}
				pipe(c, remote)
			}()
		}
	}()
}

func pipe(a, b net.Conn) {
	done := make(chan struct{}, 2)
	cp := func(dst, src net.Conn) {
		_, _ = io.Copy(dst, src)
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		} else {
			_ = dst.Close()
		}
		done <- struct{}{}
	}
	go cp(a, b)
	go cp(b, a)
	<-done
	<-done
}

func (s *ptServer) close() {
	s.mu.Lock()
	lns := s.lns
	s.lns = nil
	s.mu.Unlock()
	for _, ln := range lns {
		_ = ln.Close()
	}
}
