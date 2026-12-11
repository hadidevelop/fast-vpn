//go:build !windows

package mobile

import (
	"bufio"
	"encoding/json"
	"errors"
	"net"
	"os"
	"path/filepath"
	"syscall"

	"github.com/armanlife/arman-vpn-client/core/internal/dnstt"
	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/masque"
	"github.com/armanlife/arman-vpn-client/core/internal/psiphon"
	"github.com/armanlife/arman-vpn-client/core/internal/sshtun"
)

// The app hands over the TUN descriptor on a Unix socket in the data
// folder (only the app's user can reach it): one JSON line with the
// settings, the descriptor as SCM_RIGHTS, and one JSON line back.

const tunSocket = "tun.sock"

type tunRequest struct {
	Mode string `json:"mode"`
	MTU  int    `json:"mtu"`
	// Masque carries the MASQUE settings (MASQUE and Auto).
	Masque *masque.Options `json:"masque,omitempty"`
	// Firefox lets Auto fall back to Firefox (an account is signed in).
	Firefox bool `json:"firefox"`
	// The settings of the stream modes, for their own mode and for Auto.
	Tor     *torReq          `json:"tor,omitempty"`
	Xray    *xrayReq         `json:"xray,omitempty"`
	Psiphon *psiphon.Options `json:"psiphon,omitempty"`
	Dnstt   *dnstt.Options   `json:"dnstt,omitempty"`
	SSH     *sshtun.Options  `json:"ssh,omitempty"`
	Awg     *awgReq          `json:"awg,omitempty"`
	// Chain carries the stream mode through an outer hop (chain.go).
	Chain *chainReq `json:"chain,omitempty"`
	// Direct are Direct mode's settings.
	Direct *directReq `json:"direct,omitempty"`
	// AutoFirst names the Auto step to try first (what last worked on
	// this network, as the app remembers it per operator); the others
	// keep their order.
	AutoFirst string `json:"auto_first,omitempty"`
}

type tunReply struct {
	OK    bool   `json:"ok"`
	Error string `json:"error,omitempty"`
}

var (
	fdListener *net.UnixListener
)

// listenForTun opens the socket; ServeTun answers on it until Stop.
func listenForTun(dir string) error {
	path := filepath.Join(dir, tunSocket)
	_ = os.Remove(path)
	ln, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		return err
	}
	_ = os.Chmod(path, 0o600)
	fdListener = ln
	go func() {
		for {
			c, err := ln.AcceptUnix()
			if err != nil {
				return
			}
			go serveTunConn(c)
		}
	}()
	return nil
}

func closeTunSocket() {
	if fdListener != nil {
		_ = fdListener.Close()
		fdListener = nil
	}
}

func serveTunConn(c *net.UnixConn) {
	defer c.Close()
	fd, line, err := readFD(c)
	reply := tunReply{OK: true}
	if err == nil {
		var req tunRequest
		if err = json.Unmarshal(line, &req); err == nil {
			err = startVPN(fd, req)
		} else {
			_ = closeFD(fd)
		}
	}
	if err != nil {
		reply = tunReply{Error: err.Error()}
		logx.Warn("VPN did not start err=%s", logx.Err(err))
	}
	b, _ := json.Marshal(reply)
	_, _ = c.Write(append(b, '\n'))
}

// readFD reads the first line and the descriptor sent with it.
func readFD(c *net.UnixConn) (int, []byte, error) {
	buf := make([]byte, 4096)
	oob := make([]byte, syscall.CmsgSpace(4*4))
	n, oobn, _, _, err := c.ReadMsgUnix(buf, oob)
	if err != nil {
		return -1, nil, err
	}
	msgs, err := syscall.ParseSocketControlMessage(oob[:oobn])
	if err != nil {
		return -1, nil, err
	}
	fd := -1
	for _, m := range msgs {
		fds, err := syscall.ParseUnixRights(&m)
		if err != nil {
			continue
		}
		for _, f := range fds {
			if fd < 0 {
				fd = f
			} else {
				_ = syscall.Close(f)
			}
		}
	}
	if fd < 0 {
		return -1, nil, errors.New("no TUN descriptor came with the request")
	}
	line := buf[:n]
	// The line may come in more than one read.
	if !containsNewline(line) {
		r := bufio.NewReader(c)
		rest, err := r.ReadBytes('\n')
		if err != nil {
			_ = syscall.Close(fd)
			return -1, nil, err
		}
		line = append(line, rest...)
	}
	return fd, line, nil
}

func containsNewline(b []byte) bool {
	for _, c := range b {
		if c == '\n' {
			return true
		}
	}
	return false
}

func closeFD(fd int) error { return syscall.Close(fd) }
