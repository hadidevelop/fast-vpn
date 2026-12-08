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

### In the source only, not in the 3.2.0 APKs

These are in `core/` and `core/go.mod` but are not built into the app in this
release (Tor and dnstt are not wired into the Android VPN yet).

| Component | License | Used for |
| --- | --- | --- |
| [tor-android](https://github.com/guardianproject/tor-android) (libtor) and [Tor](https://gitlab.torproject.org/tpo/core/tor) | BSD-3-Clause | Tor client (`core/internal/tor`) |
| [lyrebird](https://gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/lyrebird) | BSD (see its LICENSE) | obfs4, meek and WebTunnel transports |
| [Snowflake](https://gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/snowflake) | BSD-3-Clause | Snowflake transport |
| [Pion](https://github.com/pion) WebRTC libraries | MIT | WebRTC for Snowflake |
| [AWS SDK for Go v2](https://github.com/aws/aws-sdk-go-v2) | Apache-2.0 | SQS rendezvous for Snowflake |
| [dnstt](https://www.bamsoftware.com/software/dnstt/) | Public domain (CC0 1.0) | DNS tunnel client (`core/internal/dnstt`) |

Other Go modules used by the core are listed in `core/go.mod` with their own licenses.

Fast VPN is not affiliated with Mozilla or Cloudflare. "Firefox" and "Mozilla"
are trademarks of the Mozilla Foundation; "WARP" and "Cloudflare" are
trademarks of Cloudflare, Inc.
