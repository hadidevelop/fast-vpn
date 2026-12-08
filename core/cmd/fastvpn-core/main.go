// Command fastvpn-core runs the core (core/mobile) as a child process of the
// Android app. It is shipped as lib/<abi>/libfastcore.so, so a crash or the
// Go runtime's memory stay out of the app's process.
//
// With -key-stdin the first line on stdin is "key <64 hex digits>" (or
// "key -"): the key for the account data, which the app keeps in the
// Android Keystore. Besides the loopback JSON API (core/doc/MOBILE.md) and
// the TUN socket, the app drives it over stdin/stdout, one reply line per
// command:
//
//	ping            -> pong
//	on              -> ok
//	off             -> ok
//	untun           -> ok (stops the VPN)
//	net <0|1>       -> ok
//	state           -> state <running 0|1> <on 0|1> <pending 0|1> <country or ->
//	speed           -> speed <down> <up>
//	quit            -> bye, then exit
//
// EOF on stdin stops the core. Licensed GPL-3.0.
package main

import (
	"bufio"
	"flag"
	"fmt"
	"os"
	"os/signal"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/tor"
	"github.com/armanlife/arman-vpn-client/core/mobile"
)

var outMu sync.Mutex

func reply(format string, args ...any) {
	outMu.Lock()
	defer outMu.Unlock()
	fmt.Fprintf(os.Stdout, format+"\n", args...)
}

func oneLine(s string) string {
	s = strings.ReplaceAll(s, "\r", " ")
	return strings.ReplaceAll(s, "\n", " ")
}

func main() {
	// The core starts itself again to run tor in its own process.
	if len(os.Args) > 1 && os.Args[1] == tor.RunArg {
		os.Exit(tor.RunMain(os.Args[2:]))
	}
	dataDir := flag.String("data-dir", "", "data folder (required)")
	tz := flag.String("tz", "", "IANA time zone of the phone")
	tzOffset := flag.Int("tz-offset", 0, "the zone's offset now, in seconds")
	keyStdin := flag.Bool("key-stdin", false, "read the account data key from the first line of stdin")
	flag.Parse()
	in := bufio.NewScanner(os.Stdin)
	if *keyStdin {
		if !in.Scan() {
			os.Exit(1)
		}
		if k, ok := strings.CutPrefix(strings.TrimSpace(in.Text()), "key "); ok && k != "-" {
			if err := mobile.SetVaultKey(k); err != nil {
				reply("error %s", oneLine(err.Error()))
				os.Exit(1)
			}
		}
	}
	if *dataDir == "" {
		fmt.Fprintln(os.Stderr, "-data-dir is required")
		os.Exit(2)
	}
	if *tz != "" {
		mobile.SetTimeZone(*tz, int32(*tzOffset))
	}
	if err := mobile.Start(*dataDir, false); err != nil {
		reply("error %s", oneLine(err.Error()))
		os.Exit(1)
	}
	deadline := time.Now().Add(30 * time.Second)
	addr := ""
	for {
		addr = mobile.DashboardAddress()
		if addr != "" {
			break
		}
		if !mobile.Running() {
			reply("error %s", oneLine(mobile.LastError()))
			os.Exit(1)
		}
		if time.Now().After(deadline) {
			reply("error the core's API did not come up")
			mobile.Stop()
			os.Exit(1)
		}
		time.Sleep(100 * time.Millisecond)
	}
	reply("ready %s", addr)

	var stopOnce sync.Once
	stop := func(code int) {
		stopOnce.Do(func() {
			mobile.Stop()
			os.Exit(code)
		})
	}
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGTERM, syscall.SIGINT, syscall.SIGHUP)
	go func() {
		<-sig
		stop(0)
	}()

	for in.Scan() {
		fields := strings.Fields(in.Text())
		if len(fields) == 0 {
			continue
		}
		switch fields[0] {
		case "ping":
			reply("pong")
		case "on":
			mobile.Connect()
			reply("ok")
		case "off":
			mobile.SetOn(false)
			reply("ok")
		case "untun":
			mobile.StopVPN()
			reply("ok")
		case "net":
			mobile.NetworkChanged(len(fields) > 1 && fields[1] == "1")
			reply("ok")
		case "state":
			country := mobile.ExitCountry()
			if country == "" {
				country = "-"
			}
			reply("state %d %d %d %s", b(mobile.Running()), b(mobile.IsOn()), b(mobile.ConnectPending()), country)
		case "speed":
			parts := strings.SplitN(mobile.Speed(), ",", 2)
			if len(parts) != 2 {
				parts = []string{"0", "0"}
			}
			reply("speed %s %s", parts[0], parts[1])
		case "quit":
			reply("bye")
			stop(0)
		default:
			reply("err unknown command")
		}
	}
	stop(0)
}

func b(v bool) int {
	if v {
		return 1
	}
	return 0
}
