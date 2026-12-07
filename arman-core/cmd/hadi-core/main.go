// Command hadi-core runs Arman VPN's core (core/mobile, the same entry point
// Arman VPN's Android app uses through gomobile) as a child process of the
// Hadi VPN Android app.
//
// Why a process and not a gomobile .aar: Hadi VPN already links Xray through
// libv2ray.aar, which is a gomobile library too. Two gomobile libraries in one
// APK collide (both ship the Java package "go" and libgojni.so), and two Go
// runtimes in one process are not supported. Shipped as
// lib/<abi>/libarmancore.so, Android unpacks it into the app's native library
// folder, where the app may execute it.
//
// The app talks to it in two ways:
//   - the core's own dashboard JSON API on loopback (sign-in, accounts,
//     locations, status), authenticated with the local token in the data
//     folder, exactly as Arman VPN's app does;
//   - this line protocol on standard input/output, for what the API does not
//     cover on a phone. Each command line gets exactly one reply line:
//
//	ping            -> pong
//	on              -> ok        (Connect: proxy on, reach Mozilla)
//	off             -> ok        (proxy off; daemon and API keep running)
//	tun <mtu>       -> tun <host> <port> <user> <password> | err <message>
//	untun           -> ok
//	net <0|1>       -> ok        (Android's network lost / available)
//	state           -> state <running 0|1> <on 0|1> <pending 0|1> <country or ->
//	speed           -> speed <down> <up>
//	quit            -> bye, then the process exits
//
// End of standard input (the app died) stops the core too.
//
// This file is part of Hadi VPN and, like Arman VPN, licensed GPL-3.0.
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

// tunReply opens the core's TUN listener (mobile.TunConfig, the SOCKS5
// listener Arman's own VPN feeds with hev-socks5-tunnel) and reports its
// address and login. Hadi VPN connects Xray's socks outbound to it instead.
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
	// The file holds a password; Hadi does not run hev-socks5-tunnel.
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
