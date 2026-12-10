//go:build !windows

package mobile

import (
	"net"
	"os"
	"path/filepath"
	"syscall"
	"testing"
)

func TestReadFDTakesDescriptorAndLine(t *testing.T) {
	path := filepath.Join(t.TempDir(), "s.sock")
	ln, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	f, err := os.CreateTemp(t.TempDir(), "fd")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	// Read the descriptor before the goroutine starts: f.Fd() races with
	// the deferred Close when the test returns first.
	sendFD := int(f.Fd())
	go func() {
		c, err := net.DialUnix("unix", nil, &net.UnixAddr{Name: path, Net: "unix"})
		if err != nil {
			return
		}
		defer c.Close()
		_, _, _ = c.WriteMsgUnix([]byte(`{"mode":"warp","mtu":1280}`+"\n"), syscall.UnixRights(sendFD), nil)
		buf := make([]byte, 16)
		_, _ = c.Read(buf)
	}()
	c, err := ln.AcceptUnix()
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	fd, line, err := readFD(c)
	if err != nil {
		t.Fatal(err)
	}
	defer syscall.Close(fd)
	if string(line) != `{"mode":"warp","mtu":1280}`+"\n" || fd < 0 {
		t.Fatalf("line %q fd %d", line, fd)
	}
}
