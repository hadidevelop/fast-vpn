# Fast VPN

A free VPN for Android with these modes:

- **Auto**: tries the ways below in turn and keeps the first that works.
- **MASQUE** and **WARP**: Cloudflare WARP over MASQUE (HTTP/2, HTTP/3) or WireGuard, no account needed.
- **Firefox account**: Mozilla's VPN servers with a free Firefox account (50 GB a month).
- **Xray**: your vless, vmess, trojan and shadowsocks configs and subscriptions, plus a free public list.
- **Psiphon** and **Tor** (Snowflake, WebTunnel, obfs4, meek, Tor over MASQUE).
- **DNS tunnel (dnstt)** and **SSH** (direct, HTTP payload, TLS SNI, WebSocket) with your own server.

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
ANDROID_NDK_HOME=/path/to/ndk scripts/fetch-natives.sh   # libtor.so, libxray.so (Psiphon is a library inside the core)
FASTVPN_KEYSTORE_FILE=release.jks FASTVPN_KEYSTORE_PASSWORD=... gradle assembleRelease
```

Release builds need the signing key; there is no debug-key fallback.
`FASTVPN_KEY_ALIAS` (default `fastvpn`) and `FASTVPN_KEY_PASSWORD` (default: the
store password) are optional. CI reads them from the repository secrets
`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`, and a
`v*` tag publishes a release with the APKs and the source.

## Signed list of public subscriptions

The app reads the list of public Xray subscriptions from `public-subs.json` on
`main` and takes it only with a valid detached signature in
`public-subs.json.sig`, checked by the core against the update key
(`core/internal/signing`, Ed25519, the same key and check as the desktop
updates). The list's `version` only grows: the app refuses a list older than
one it has accepted. Without a good signature (or in a build without the
key) the app keeps its built-in list (`Config.PUBLIC_SUBS`).

To publish a change (the private key is never in the repository or CI of
this app):

```sh
# 1. edit public-subs.json and raise "version"
# 2. sign it with the update key (ARMAN_VPN_SIGNING_KEY, base64, or ARMAN_VPN_SIGNING_KEY_FILE)
cd core && go run ./tools/sign ../public-subs.json      # writes ../public-subs.json.sig
# 3. commit both files to main
```

Builds embed the public half from `FASTVPN_UPDATE_PUBKEY` (CI: the repository
variable of that name; `cd core && go run ./tools/sign -public` prints it), or
derive it when `ARMAN_VPN_SIGNING_KEY` / `ARMAN_VPN_SIGNING_KEY_FILE` is set
(`scripts/build-core.sh`).

## License

GPL-3.0. See `LICENSE` and `NOTICE.md`.
