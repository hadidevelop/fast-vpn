//go:build android && cgo

package tor

/*
#cgo LDFLAGS: -ldl
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>

typedef void *(*cfg_new_fn)(void);
typedef int (*cfg_cmdline_fn)(void *, int, char **);
typedef int (*run_main_fn)(const void *);

// Runs tor from libtor.so (tor-android's build, which exports tor_api.h).
static int fv_run_tor(const char *lib, int argc, char **argv, char *err, int errlen) {
	void *h = dlopen(lib, RTLD_NOW | RTLD_LOCAL);
	if (!h) {
		snprintf(err, errlen, "%s", dlerror());
		return -100;
	}
	cfg_new_fn cfg_new = (cfg_new_fn)dlsym(h, "tor_main_configuration_new");
	cfg_cmdline_fn cfg_cmdline = (cfg_cmdline_fn)dlsym(h, "tor_main_configuration_set_command_line");
	run_main_fn run_main = (run_main_fn)dlsym(h, "tor_run_main");
	if (!cfg_new || !cfg_cmdline || !run_main) {
		snprintf(err, errlen, "libtor.so lacks tor_api");
		return -101;
	}
	void *cfg = cfg_new();
	if (!cfg || cfg_cmdline(cfg, argc, argv) != 0) {
		snprintf(err, errlen, "tor configuration failed");
		return -102;
	}
	return run_main(cfg);
}
*/
import "C"

import (
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"unsafe"
)

// libPath is libtor.so beside the core (the app's native library folder).
func libPath() string {
	exe, err := os.Executable()
	if err != nil {
		return ""
	}
	p := filepath.Join(filepath.Dir(exe), "libtor.so")
	if _, err := os.Stat(p); err != nil {
		return ""
	}
	return p
}

// RunMain runs tor with args (after RunArg) in this process and returns
// its exit code. Only the child process the Client starts calls it.
func RunMain(args []string) int {
	runtime.LockOSThread()
	lib := libPath()
	if lib == "" {
		fmt.Fprintln(os.Stderr, "libtor.so is missing")
		return 1
	}
	argv := append([]string{"tor"}, args...)
	cargs := make([]*C.char, len(argv)+1)
	for i, a := range argv {
		cargs[i] = C.CString(a)
	}
	clib := C.CString(lib)
	errbuf := (*C.char)(C.malloc(512))
	rc := C.fv_run_tor(clib, C.int(len(argv)), (**C.char)(unsafe.Pointer(&cargs[0])), errbuf, 512)
	if rc < -99 {
		fmt.Fprintln(os.Stderr, "tor:", C.GoString(errbuf))
	}
	return int(rc)
}
