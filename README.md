# Fast VPN

A free VPN for Android with these modes:

- **Auto**: tries the ways below in turn and keeps the first that works.
- **MASQUE** and **WARP**: Cloudflare WARP over MASQUE (HTTP/2, HTTP/3) or WireGuard, no account needed.
- **Firefox account**: Mozilla's VPN servers with a free Firefox account (50 GB a month).
- **Xray**: your vless, vmess, trojan and shadowsocks configs and subscriptions, plus a free public list.
- **Psiphon** and **Tor** (Snowflake, WebTunnel, obfs4, meek, Tor over MASQUE).
- **DNS tunnel (dnstt)**, **SSH** (direct, HTTP payload, TLS SNI, WebSocket) and **AmneziaWG** (standard .conf) with your own server.
- **Direct**: no server, TLS fragmented straight to the sites.

The DNS tunnel needs only a resolver IP once a dnstt server is imported: the
DNS screen keeps a list of resolvers, a scanner finds the ones that pass the
tunnel on the user's network (Iranian ISP and public resolvers, or any range),
and tapping one connects. To run a server: `server/README.md`
(one-line setup, `server/dnstt-setup.sh`).

Any two to five of these can be chained, each through the one before
(`core/mobile/chain.go`), and **Connect with one IP** connects through a single
Cloudflare MASQUE/WARP IP or a clean CDN IP for an Xray config.
Research notes: `docs/RESEARCH.md`.

Persian (RTL) and English, Android 7.0+ (API 24). Kill switch, automatic
reconnect, connect on boot, Quick Settings tile, Iranian sites directly, split
tunnel by app, and sharing the VPN with other devices over Wi-Fi or hotspot
(HTTP and SOCKS5 on one port, optional login).

## Layout

- `app/` the Android app (Kotlin, Jetpack Compose).
- `core/` the Go core, run by the app as `libfastcore.so`. See `core/doc/MOBILE.md`.
- `scripts/build-core.sh` builds the core for each ABI with the NDK.

## Build

```sh
ANDROID_NDK_HOME=/path/to/ndk scripts/build-core.sh armeabi-v7a arm64-v8a x86_64
ANDROID_NDK_HOME=/path/to/ndk scripts/fetch-natives.sh   # libtor.so, libxray.so, libpsiphon.so
FASTVPN_KEYSTORE_FILE=release.jks FASTVPN_KEYSTORE_PASSWORD=... gradle assembleRelease
```

Release builds need the signing key; there is no debug-key fallback.
`FASTVPN_KEY_ALIAS` (default `fastvpn`) and `FASTVPN_KEY_PASSWORD` (default: the
store password) are optional. CI reads them from the repository secrets
`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`, and a
`v*` tag publishes a release with the APKs and the source.

## License

GPL-3.0. See `LICENSE` and `NOTICE.md`.
