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
| `POST cfscan` `{"link","sni","ports","ipv6","limit"}` | clean Cloudflare IP scan (`internal/cfscan`): one random host per IPv4 /24 of Cloudflare's published ranges (and random IPv6 ones with `ipv6`), shuffled, on each of `ports` (Cloudflare HTTPS ports only; default the config's port, else 443), at most `limit` pairs (1500 by default, 12000 at most). Each probe: TCP, TLS with Firefox's hello and the config's SNI (certificate verified), then `GET /cdn-cgi/trace` (a handshake with no data after it fails), within 2.5 s; 24 at once (12 on 32-bit). NDJSON: `{type: "start", total, sni, ports}`, `{type: "ip", result: {ip, port, ms, tcp_ms, tls_ms, colo}}` per working address, `{type: "progress", done, ok, total}` at most every 300 ms, last `{type: "result", results}` (fastest 100). One scan at a time (409). Closing the connection stops it. Direct sockets: the app is outside its own VPN, so it measures the phone's network connected or not |
| `POST cfscan/inspect` `{"links"}` | per link `{index, ok, sni, host, port, tls, network, error}`: whether a clean IP can carry it (VLESS/VMess/Trojan over ws, grpc, httpupgrade or xhttp, TLS or none, with a domain for SNI/Host) |
| `POST cfscan/apply` `{"link","ips":[{ip,port}],"suffix"}` | `{links}`: copies of the config with the address (and port when given) replaced; SNI and Host written out with the old domain when the link left them implicit; the name gets the suffix (default `· <ip>`) |
| `GET exit` | where the VPN's traffic leaves from, `{"ip","country","source","ms"}` (`country` an upper-case ISO code, empty when unknown or Tor's `T1`): Cloudflare's trace at `https://1.1.1.1/cdn-cgi/trace`, then `www.cloudflare.com`'s, then `api.ip.sb/geoip`, asked through the VPN the way sharing carries a connection (every mode), within 25 s; waits while the VPN connects; 409 when it is off. Home asks once per connect, reconnect, network or location change; it is never polled |
| `GET fetch?url=` | a file of the app's own release, fetched through the VPN for the in-app updater (the app is left out of its VPN): HTTPS to `api.github.com`, `github.com`, `objects.githubusercontent.com`, `release-assets.githubusercontent.com` and `github-releases.githubusercontent.com` only, redirects included (400 otherwise); `Range` passed on, and the status, `Content-Length` and `Content-Range` passed back, so the app resumes; 409 when the VPN is off. The app checks the SHA-256 and the signature itself |
| `GET routes/iran` | `exclude` (Android 13+, `excludeRoute`), `include` and `coverage` (older Android: routes without Iran's /17 and larger blocks) |

## App updates

`Updater.kt` checks GitHub's latest release (every 6 hours, by a periodic
job on any network, and at start), downloads the APK for the phone's ABI
(the universal one otherwise) into the app's own storage, resuming with
HTTP Range after any break (backoff 2-30 s; six attempts in a row without
a new byte stop it until the next run), through the VPN by `fetch` while
it is connected and directly by turns, and checks the free space, the
length, the SHA-256 from `FastVPN-<v>-SHA256SUMS.txt` (hashed while it is
written) and the signer (the installed app's and the pinned release
certificate). A ready update installs by PackageInstaller when the app
leaves the screen with the VPN off (silently on Android 12+ once the app
installed itself); with the VPN on a notification offers it, or it waits
for the VPN to go off. After an update that stopped the VPN,
`MY_PACKAGE_REPLACED` connects again unless always-on already did. A copy
signed with another key (a debug or CI build) cannot take a release
(Android: INCOMPATIBLE); Settings says to install the release APK once.

## Security

- Account files and credentials, and the WARP identity, are AES-256-GCM
  (`internal/vault`) with the key the app keeps wrapped by the Android
  Keystore, else a key derived from a random per-device secret.
- Only the system's root certificates are trusted, not ones the user added.
- Destinations are never logged (`logx.NoTargets`) and the connection list
  keeps nothing (`Daemon.KeepNoDestinations`).
