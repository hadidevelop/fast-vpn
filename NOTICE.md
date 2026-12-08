# Notice

Fast VPN is licensed under the GNU General Public License version 3 (see `LICENSE`).

## Core

`core/` is the core of Arman VPN (https://github.com/armanlife/arman-vpn-client),
GPL-3.0, by its authors. This project adds `core/cmd/fastvpn-core` (the Android
process), the gVisor TUN stack, in-process WARP, sharing and the encrypted
account store.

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

Other Go modules used by the core are listed in `core/go.mod` with their own licenses.

Fast VPN is not affiliated with Mozilla or Cloudflare. "Firefox" and "Mozilla"
are trademarks of the Mozilla Foundation; "WARP" and "Cloudflare" are
trademarks of Cloudflare, Inc.
