// Package mobile is the core of the Android app: cmd/fastvpn-core runs it
// as a child process of the app. It starts the same daemon the desktop
// binary runs, with the data folder the app chooses; the app talks to it
// through the dashboard's HTTP API on loopback (plus /api/mobile/), and
// hands over the VPN's TUN descriptor on a Unix socket (fdpass.go), whose
// packets go into the gVisor stack here (vpn.go).
package mobile

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/config"
	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/netstate"
	"github.com/armanlife/arman-vpn-client/core/internal/service"
	"github.com/armanlife/arman-vpn-client/core/internal/warp"
)

var (
	mu      sync.Mutex
	running *service.Daemon
	done    chan struct{}
	// runDir is the running daemon's data folder.
	runDir string
	// stopErr and stoppedAt are why and when the daemon last stopped by
	// itself (Run returned without Stop).
	stopErr   error
	stoppedAt time.Time
)

// restartPause is how soon after stopping by itself the core may start
// again: the app asks to start it on every poll, and a start that fails
// at once (its port taken) would otherwise loop.
const restartPause = 5 * time.Second

// Start runs the daemon with its data in dataDir (created when missing),
// with the proxy on or off (SetOn). It returns once the daemon is started;
// Run continues in the background.
// SetTimeZone sets the core's local time to the phone's: Go on Android does
// not read the phone's time zone and keeps UTC, so a day (the data usage,
// the logs) would start at UTC midnight (03:30 in Tehran). name is the IANA
// zone (Asia/Tehran), found in Android's own time zone data; offsetSeconds,
// the zone's offset now, stands in when it is not there.
func SetTimeZone(name string, offsetSeconds int32) {
	if loc, err := time.LoadLocation(name); err == nil {
		time.Local = loc
		return
	}
	time.Local = time.FixedZone(name, int(offsetSeconds))
}

// SetWarpEngine tells the core where the WARP engine is: the app's native
// library folder's libaether.so. Called before Start; an empty path, or a
// file that is not there, leaves WARP unavailable.
func SetWarpEngine(path string) { warp.SetBinary(path) }

func Start(dataDir string, on bool) error {
	mu.Lock()
	defer mu.Unlock()
	if running != nil {
		return errors.New("already running")
	}
	if stopErr != nil && time.Since(stoppedAt) < restartPause {
		return fmt.Errorf("the core stopped a moment ago: %w", stopErr)
	}
	paths, err := service.ResolveDataPaths(dataDir)
	if err != nil {
		return err
	}
	// The token of an earlier run would let the app trust whatever answers
	// on the API port before this run has bound it; Run writes a new one
	// once it has.
	_ = os.Remove(paths.LocalToken)
	// hev-socks5-tunnel's configuration from before 3.1.
	_ = os.Remove(filepath.Join(paths.Dir, "tun2socks.yml"))
	// What the app's in-app updates of 1.0.6 downloaded: nothing removes it
	// now that the app no longer installs updates.
	_ = os.RemoveAll(filepath.Join(paths.Dir, "update"))
	if err := useAndroidRoots(paths.Dir); err != nil {
		return err
	}
	if err := neverSleep(paths.Config); err != nil {
		return err
	}
	checkPidfd()
	limitMemory()
	if err := prepareVault(paths.Dir); err != nil {
		return fmt.Errorf("account data: %w", err)
	}
	logx.NoTargets.Store(true)
	registerAPI()
	crashes := catchCrashes(paths.Dir)
	previous := startDiagnostics(paths.Dir, paths.LogDir)
	d, err := service.NewDaemon(paths, false)
	if err != nil {
		stopDiagnostics(paths.Dir)
		return err
	}
	logCrashes(crashes)
	logDiagnostics(previous)
	runDir = paths.Dir
	// Each Android user gets its own listener, protected by its local token.
	d.UsePrivateDashboard()
	d.KeepNoDestinations()
	d.ClearStaleChainUpstream()
	if err := listenForTun(paths.Dir); err != nil {
		stopDiagnostics(paths.Dir)
		return err
	}
	if !on {
		d.Off()
	}
	running, done = d, make(chan struct{})
	stopErr = nil
	finished := done
	go func() {
		defer close(finished)
		err := d.Run()
		// Run ended by itself (it could not start, for one): the core no
		// longer runs, so Running says so and Start may try again after
		// restartPause.
		mu.Lock()
		if running == d {
			running, done = nil, nil
			if err == nil {
				err = errors.New("the service ended")
			}
			stopErr, stoppedAt = err, time.Now()
			logx.Error("the core stopped err=%s", logx.Err(err))
			stopDiagnostics(paths.Dir)
		}
		mu.Unlock()
	}()
	return nil
}

// Stop shuts the daemon down and waits for it (bounded by the daemon).
func Stop() {
	StopVPN()
	stopShare()
	closeTunSocket()
	StopTun()
	mu.Lock()
	d, finished := running, done
	running, done = nil, nil
	mu.Unlock()
	if d == nil {
		return
	}
	d.Shutdown()
	<-finished
	stopDiagnostics(runDir)
}

// Note writes what the app saw into the core's log ("android: ..."): the
// device, the memory warnings Android sends, the VPN service's end, so a log
// shows what happened around a run that ended.
func Note(message string) { logx.Info("android: %s", message) }

// SetOn turns the proxy on or off; the daemon and its API keep running.
func SetOn(on bool) {
	mu.Lock()
	d := running
	mu.Unlock()
	if d != nil {
		d.SetOn(on)
	}
}

// Connect turns the proxy on and tries to reach Mozilla within a minute.
func Connect() {
	mu.Lock()
	d := running
	mu.Unlock()
	if d != nil {
		d.Connect()
	}
}

// IsOn reports whether the proxy is on; false once the core gave up a
// connect, which the app then turns off with its VPN.
func IsOn() bool {
	mu.Lock()
	d := running
	mu.Unlock()
	return d != nil && d.IsOn()
}

// ConnectPending keeps the Android notification in its connecting state
// during the core's explicit connection attempts.
func ConnectPending() bool {
	mu.Lock()
	d := running
	mu.Unlock()
	return d != nil && d.ConnectPending()
}

// NetworkChanged tells the core about Android's network: connected or
// not, after a change (Daemon.NetworkChanged). The state is kept even while
// no core runs, for the next one.
func NetworkChanged(connected bool) {
	mu.Lock()
	d := running
	mu.Unlock()
	if connected {
		vpnNetworkChanged()
	}
	if d != nil {
		d.NetworkChanged(connected)
		return
	}
	netstate.Report(connected)
}

// LastError is why the core last stopped by itself, or "".
func LastError() string {
	mu.Lock()
	defer mu.Unlock()
	if stopErr == nil {
		return ""
	}
	return stopErr.Error()
}

// DashboardAddress is the local API's address, or empty until it is ready.
func DashboardAddress() string {
	mu.Lock()
	d := running
	mu.Unlock()
	if d == nil {
		return ""
	}
	return d.PrivateDashboardAddress()
}

// DirectApps lists, one per line, the apps of the routing region that the
// VPN leaves out (Daemon.DirectApps).
func DirectApps() string {
	mu.Lock()
	d := running
	mu.Unlock()
	if d == nil {
		return ""
	}
	return strings.Join(d.DirectApps(), "\n")
}

// ExitCountry is the country code the traffic leaves from, or "" while it
// is unknown (Daemon.ExitCountry).
func ExitCountry() string {
	mu.Lock()
	d := running
	mu.Unlock()
	if d == nil {
		return ""
	}
	return d.ExitCountry()
}

// ProxyAddress is where apps on this phone reach the proxy, such as
// 127.0.0.1:10810 (Daemon.ProxyEndpoint); "" when the core does not run or
// its proxy does not listen (off, waiting, failed, restarting).
// The notification shows it in proxy mode.
func ProxyAddress() string {
	mu.Lock()
	d := running
	mu.Unlock()
	if d == nil {
		return ""
	}
	addr, _, _ := d.ProxyEndpoint()
	return addr
}

// neverSleep sets proxy.idle_sleep to 0 in the config at path: the phone
// keeps its connection to Mozilla open while it is on (the user turned the
// whole phone's VPN on), and the app does not offer the setting there.
func neverSleep(path string) error {
	cfg, _, err := config.Load(path)
	if err != nil {
		return err
	}
	if cfg.Proxy.IdleSleep == 0 {
		return nil
	}
	cfg.Proxy.IdleSleep = 0
	return config.Save(path, cfg)
}

// Speed is the proxy's current speed in bytes per second, "down,up" (a
// few seconds' average); "0,0" while it is off. The notification shows it
// when the user asked for it.
func Speed() string {
	if s := currentVPN(); s != nil {
		return strconv.FormatInt(s.down.Load(), 10) + "," + strconv.FormatInt(s.up.Load(), 10)
	}
	mu.Lock()
	d := running
	mu.Unlock()
	if d == nil {
		return "0,0"
	}
	down, up := d.Speed()
	return strconv.FormatInt(down, 10) + "," + strconv.FormatInt(up, 10)
}

// Running reports whether the daemon was started and not stopped.
func Running() bool {
	mu.Lock()
	defer mu.Unlock()
	return running != nil
}

// TunMTU is tun.mtu, the VPN interface's MTU the user chose, or 0 for the
// app's own; the app sets its VPN to it (CoreService.kt), and TunConfig
// uses it too.
func TunMTU() int32 {
	mu.Lock()
	defer mu.Unlock()
	if running == nil {
		return 0
	}
	return int32(running.TunMTU())
}

// StopTun closes the daemon's TUN listener, which nothing on the phone
// uses any more; a listener an older app opened goes with it.
func StopTun() {
	mu.Lock()
	d := running
	mu.Unlock()
	if d != nil {
		d.CloseTunListener()
	}
}
