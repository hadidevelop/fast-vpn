# The Android core

The app runs the core as a child process (`cmd/fastvpn-core`, shipped as
`lib/<abi>/libfastcore.so`), built with the tag `with_gvisor`
(`scripts/build-core.sh`). It talks to it three ways; there is no gomobile
library.

| Channel | Used for |
| --- | --- |
| stdin/stdout lines | start (`-key-stdin`: first line `key <64 hex>`), `on`, `off`, `net 0/1`, `state`, `speed`, `untun` (stop the VPN), `quit` |
| Dashboard API on loopback (`X-Local-Token`) | accounts, sign-in, settings, `/api/locations` (servers with `ping_ms`, `city` when Mozilla names one), `/api/locations/ping` (real delay through each location), and the `/api/mobile/` endpoints below |
| `tun.sock` in the data folder | the VPN's TUN descriptor (SCM_RIGHTS) with one JSON line `{"mode":"firefox"|"warp","mtu":1500}`; the core answers `{"ok":true}` or `{"error":"..."}` |

## Data path

`VpnService` TUN fd -> `internal/netstack` (gVisor: SACK, CUBIC, receive
and send buffers auto-tuned within a range, up to 4 packet goroutines,
smaller buffers and `debug.SetMemoryLimit` on 32-bit builds) -> per flow:

- Firefox mode: fake DNS (`tun.FakeDNS`) gives each name an address, and
  each TCP/UDP flow goes to `Daemon.DialTunnel`/`DialTunnelUDP`, the same
  rules and routing as the proxy (Iranian sites directly when
  `routing.enabled` with region `ir`).
- WARP mode: `internal/wgwarp`, WireGuard (wireguard-go) to Cloudflare WARP
  in process, its inside another gVisor stack. DNS goes through WARP as
  UDP. The device registers with the WARP API on first use; its identity
  is in `warp-wg/` (encrypted). Endpoints are scanned by timing a real
  handshake; the fastest that completes one is used.

The app excludes itself from the VPN, so the core's own sockets go directly.

## /api/mobile/

| Request | Answer |
| --- | --- |
| `GET status` | VPN `mode`, `state` (off, connecting, connected, reconnecting, failed), `error`, `ping_ms`, `down`/`up` (bytes/s), totals, `core_on`, `share`, `warp_plus` |
| `POST vpn/stop` | stops the VPN |
| `GET warp` | WARP status with the last scan |
| `POST warp/scan` | scans endpoints, `{"endpoints":[{"endpoint","ping_ms","error"}]}` fastest first |
| `POST warp/license` `{"license"}` | applies a WARP+ key |
| `POST warp/endpoint` `{"endpoint"}` | fixes the endpoint; `""` goes back to the fastest |
| `GET/POST share` `{"on","addresses","port","username","password"}` | sharing: HTTP and SOCKS5 on one port, only on the addresses given (the app passes its Wi-Fi and hotspot addresses), a client blocked after 5 failed logins; each connection goes the way the VPN's mode carries the phone's own (tunnel, stream path, or Firefox proxy), waiting while the VPN connects or reconnects; an address that cannot be listened on is skipped |
| `POST xray/ping` `{"configs","stream"}` | the real delay of every config (up to 400): a small page (`cp.cloudflare.com/generate_204`) fetched through each, at most 6 at once and 5 s each, through Xrays of at most 24 configs (the next started while one is measured; one Xray refuses its configs, they are split in halves until the wrong one fails alone). With `stream` NDJSON: `{type: "start", indexes}`, `{type: "config", result: {index, name, ping_ms, error}}` per config as it finishes (an unreadable one at once, failed), last `{type: "result", results}` fastest first. Closing the connection stops it. The core's own sockets go around the VPN, so this works connected or not |
| `GET exit` | where the VPN's traffic leaves from, `{"ip","country","source","ms"}` (`country` an upper-case ISO code, empty when unknown or Tor's `T1`): Cloudflare's trace at `https://1.1.1.1/cdn-cgi/trace`, then `www.cloudflare.com`'s, then `api.ip.sb/geoip`, asked through the VPN the way sharing carries a connection (every mode), within 25 s; waits while the VPN connects; 409 when it is off. Home asks once per connect, reconnect, network or location change; it is never polled |
| `GET routes/iran` | `exclude` (Android 13+, `excludeRoute`), `include` and `coverage` (older Android: routes without Iran's /17 and larger blocks) |

## Security

- Account files and credentials, and the WARP identity, are AES-256-GCM
  (`internal/vault`) with the key the app keeps wrapped by the Android
  Keystore, else a key derived from a random per-device secret.
- Only the system's root certificates are trusted, not ones the user added.
- Destinations are never logged (`logx.NoTargets`) and the connection list
  keeps nothing (`Daemon.KeepNoDestinations`).
