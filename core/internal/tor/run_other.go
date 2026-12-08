//go:build !android || !cgo

package tor

import (
	"fmt"
	"os"
	"os/exec"
	"syscall"
)

// libPath is a tor executable on PATH (for development off Android).
func libPath() string {
	p, err := exec.LookPath("tor")
	if err != nil {
		return ""
	}
	return p
}

// RunMain replaces this process with tor.
func RunMain(args []string) int {
	p := libPath()
	if p == "" {
		fmt.Fprintln(os.Stderr, "tor is not installed")
		return 1
	}
	err := syscall.Exec(p, append([]string{"tor"}, args...), os.Environ())
	fmt.Fprintln(os.Stderr, "tor:", err)
	return 1
}
