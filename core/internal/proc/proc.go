// Package proc starts the helper programs the core runs beside itself
// (tor, xray, psiphon) so that they end with the core.
package proc

import (
	"bufio"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"time"
)

// Beside is the path of name in the core executable's folder (the app's
// native library folder on Android), or "" when it is not there.
func Beside(name string) string {
	exe, err := os.Executable()
	if err != nil {
		return ""
	}
	p := filepath.Join(filepath.Dir(exe), name)
	if st, err := os.Stat(p); err != nil || st.IsDir() {
		return ""
	}
	return p
}

// Command is exec.Command for a helper: it is killed when the core dies.
func Command(path string, args ...string) *exec.Cmd {
	cmd := exec.Command(path, args...)
	bind(cmd)
	return cmd
}

// Lines calls fn for each line of r until it ends.
func Lines(r io.Reader, fn func(string)) {
	sc := bufio.NewScanner(r)
	sc.Buffer(make([]byte, 64*1024), 1024*1024)
	for sc.Scan() {
		fn(sc.Text())
	}
}

// FreePorts returns n loopback TCP ports that were free a moment ago.
func FreePorts(n int) ([]int, error) {
	var lns []net.Listener
	defer func() {
		for _, l := range lns {
			_ = l.Close()
		}
	}()
	var out []int
	for i := 0; i < n; i++ {
		l, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			return nil, err
		}
		lns = append(lns, l)
		out = append(out, l.Addr().(*net.TCPAddr).Port)
	}
	return out, nil
}

// WaitPort waits until something listens on the loopback port.
func WaitPort(port int, limit time.Duration, exited <-chan struct{}) bool {
	end := time.Now().Add(limit)
	addr := net.JoinHostPort("127.0.0.1", strconv.Itoa(port))
	for time.Now().Before(end) {
		c, err := net.DialTimeout("tcp", addr, 300*time.Millisecond)
		if err == nil {
			_ = c.Close()
			return true
		}
		select {
		case <-exited:
			return false
		case <-time.After(150 * time.Millisecond):
		}
	}
	return false
}
