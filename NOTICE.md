# Notice

Fast VPN is licensed under the GNU General Public License version 3 (see `LICENSE`).

## Core

`core/` is the core of Arman VPN (https://github.com/armanlife/arman-vpn-client),
GPL-3.0, by its authors. This project adds `core/cmd/fastvpn-core` (the Android
process), the gVisor TUN stack, in-process WARP, WARP over MASQUE, sharing and
the encrypted account store.

## Third-party components

| Component | License | Used for |
| --- | --- | --- |
| [gVisor](https://github.com/google/gvisor) netstack | Apache-2.0 | TUN network stack in the core |
| [wireguard-go](https://git.zx2c4.com/wireguard-go) | MIT | WARP mode |
| [ZXing](https://github.com/zxing/zxing) core | Apache-2.0 | QR codes for sharing |
| [circle-flags](https://github.com/HatScripts/circle-flags) | MIT | Country flags |
| [Material Symbols](https://github.com/google/material-design-icons) | Apache-2.0 | Icons |
| [Vazirmatn](https://github.com/rastikerdar/vazirmatn) | SIL OFL 1.1 | Font (`app/src/main/assets/fonts/Vazirmatn-OFL.txt`) |
| AndroidX, Jetpack Compose, Kotlin coroutines | Apache-2.0 | App framework |
| [usque](https://github.com/Diniboy1123/usque) | MIT | Protocol details followed by the MASQUE code in `core/internal/masque` |
| [connect-ip-go](https://github.com/Diniboy1123/connect-ip-go) (fork of quic-go/connect-ip-go) | MIT | MASQUE CONNECT-IP |
| [quic-go](https://github.com/quic-go/quic-go) | MIT | HTTP/3 and QUIC for MASQUE |
| [tor-android](https://github.com/guardianproject/tor-android) 0.4.9.18.1 (libtor) and [Tor](https://gitlab.torproject.org/tpo/core/tor) | BSD-3-Clause | Tor mode: `lib/<abi>/libtor.so`, unmodified from Maven Central, run in its own process |
| [lyrebird](https://gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/lyrebird) and [goptlib](https://gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/goptlib) | BSD-3-Clause | obfs4, meek and WebTunnel transports |
| [Snowflake](https://gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/snowflake) and [WebTunnel](https://gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/webtunnel) | BSD-3-Clause | Snowflake and WebTunnel transports |
| [Pion](https://github.com/pion) WebRTC libraries | MIT | WebRTC for Snowflake |
| [AWS SDK for Go v2](https://github.com/aws/aws-sdk-go-v2) and smithy-go | Apache-2.0 | SQS rendezvous for Snowflake |
| [dnstt](https://www.bamsoftware.com/software/dnstt/) | Public domain (CC0 1.0) | DNS tunnel mode (`core/internal/dnstt`) |
| [kcp-go](https://github.com/xtaci/kcp-go) and [smux](https://github.com/xtaci/smux) | MIT | dnstt session and streams |
| [flynn/noise](https://github.com/flynn/noise) | BSD-3-Clause | dnstt's Noise channel |
| [golang.org/x/crypto/ssh](https://pkg.go.dev/golang.org/x/crypto/ssh) | BSD-3-Clause | SSH mode (`core/internal/sshtun`) |
| [Xray-core](https://github.com/XTLS/Xray-core) v26.11.9 | MPL-2.0 | Xray mode: `lib/<abi>/libxray.so`, the official release binary unmodified (Android builds for arm64-v8a and x86_64, the Linux arm32-v7a build for armeabi-v7a); source at the upstream tag `v26.11.9` |
| [psiphon-tunnel-core](https://github.com/Psiphon-Labs/psiphon-tunnel-core) v2.0.44 | GPL-3.0 | Psiphon mode: linked into `libfastcore.so` as a Go library (`core/internal/psiphon`, upstream commit `97c7eb11de4e`, tag v2.0.44). Two of its modules are in `core/third_party` because Go does not apply a dependency's `replace`: `psiphon-dtls` (Psiphon's patched pion/dtls v2, MIT, as upstream ships it in `replace/dtls`) and `psiphon-quic-go` (Psiphon-Labs/quic-go, MIT, tests removed, with quic-go/qpack v0.4.0 (MIT) copied in as `internal/qpack04` because the core's own quic-go needs qpack v0.6.0) |

### Adapted code

| Source | License | What |
| --- | --- | --- |
| [Aether](https://github.com/QW-AI-Code/Aether) | AGPL-3.0-or-later (combined under GPL-3.0 section 13) | The way Psiphon's console client is built and configured for Android (from `native/aether/psiphon-build.sh`, `PsiphonBootstrap.kt`, `PsiphonEngine.kt`, `PsiphonTransport.kt`), shipping Xray as `libxray.so`, and the NapsternetV `.npvt`/`NPVO1` readers (`NpvtCodec.kt`, `NpvoCodec.kt`) rewritten in Go in `core/internal/npv`. `core/internal/npv/wb.bin` (white-box tables) is taken from Aether unchanged. Aether's Rust engine is not used. |
| [Pantegnos](https://github.com/FrontierTM/Pantegnos) | AGPL-3.0 | Credited by Aether for the NPVS format; NPVS files (and `gen2-wb.bin`) are not read by this release. |

The AGPL-3.0 text is in `third_party/AGPL-3.0.txt`.

Only unlocked NapsternetV configs are imported; locked, password protected,
device bound or expired ones are refused.

The Xray mode offers by default the free public lists of
[PulseConfigs](https://github.com/drmikecrypto/PulseConfigs) (MIT); the
servers in them belong to unknown third parties.

Other Go modules used by the core are listed in `core/go.mod` with their own licenses.

Fast VPN is not affiliated with Mozilla or Cloudflare. "Firefox" and "Mozilla"
are trademarks of the Mozilla Foundation; "WARP" and "Cloudflare" are
trademarks of Cloudflare, Inc.
