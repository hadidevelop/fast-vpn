// Command fastvpn-core runs the core (core/mobile) as a child process of the
// Android app. It is shipped as lib/<abi>/libfastcore.so. A gomobile .aar is
// not used because libv2ray.aar is already a gomobile library in the same APK.
//
// Besides the loopback JSON API, the app drives it over stdin/stdout, one
// reply line per command:
//
//	ping            -> pong
//	on              -> ok
//	off             -> ok
//	tun <mtu>       -> tun <host> <port> <user> <password> | err <message>
//	untun           -> ok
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
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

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
	dataDir := flag.String("data-dir", "", "data folder (required)")
	tz := flag.String("tz", "", "IANA time zone of the phone")
	tzOffset := flag.Int("tz-offset", 0, "the zone's offset now, in seconds")
	flag.Parse()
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

	in := bufio.NewScanner(os.Stdin)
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
		case "tun":
			mtu := int64(1500)
			if len(fields) > 1 {
				if v, err := strconv.ParseInt(fields[1], 10, 32); err == nil {
					mtu = v
				}
			}
			reply("%s", tunReply(int32(mtu)))
		case "untun":
			mobile.StopTun()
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

// tunReply opens the core's SOCKS5 TUN listener and reports its address and
// login; the app points Xray's socks outbound at it.
func tunReply(mtu int32) string {
	path, err := mobile.TunConfig(mtu)
	if err != nil {
		return "err " + oneLine(err.Error())
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return "err " + oneLine(err.Error())
	}
	host, port, user, pass := parseSocks(string(raw))
	if host == "" || port == "" {
		return "err the TUN listener's address is missing"
	}
	// The file holds a password and is not needed after this.
	_ = os.Remove(path)
	return fmt.Sprintf("tun %s %s %s %s", host, port, orDash(user), orDash(pass))
}

func orDash(s string) string {
	if s == "" {
		return "-"
	}
	return s
}

// parseSocks reads the socks5 section of the YAML mobile.tun2socksConfig
// writes (fixed layout: two-space keys, single-quoted strings).
func parseSocks(yml string) (host, port, user, pass string) {
	inSocks := false
	for _, line := range strings.Split(yml, "\n") {
		if !strings.HasPrefix(line, " ") {
			inSocks = strings.TrimSpace(line) == "socks5:"
			continue
		}
		if !inSocks {
			continue
		}
		k, v, ok := strings.Cut(strings.TrimSpace(line), ":")
		if !ok {
			continue
		}
		v = strings.Trim(strings.TrimSpace(v), "'")
		switch k {
		case "address":
			host = v
		case "port":
			port = v
		case "username":
			user = v
		case "password":
			pass = v
		}
	}
	return
}
