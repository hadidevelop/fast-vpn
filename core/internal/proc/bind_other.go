//go:build !linux

package proc

import "os/exec"

func bind(*exec.Cmd) {}
