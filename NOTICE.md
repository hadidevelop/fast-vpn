# Notices and credits

**Hadi VPN** (HaDi VPN) is distributed under the **GNU General Public License v3.0** (see `LICENSE`),
because it includes and links code from Arman VPN, which is GPL-3.0.

## Arman VPN (GPL-3.0)

The "Firefox account" connection mode is powered by the core of **Arman VPN**
(https://github.com/armanlife/arman-vpn-client), Copyright © the Arman VPN authors, licensed GPL-3.0.

- `arman-core/` is Arman VPN's `core/` directory (Go), unmodified except for the new file
  `arman-core/cmd/hadi-core/main.go` (a small launcher written for Hadi VPN, also GPL-3.0).
- `app/src/main/java/com/hark/vpn/ui/SignInScreen.kt` ports Arman VPN's in-app Firefox sign-in
  (`app/lib/ui/browser_signin.dart`, WebChannel hook) to Kotlin.
- Arman VPN is an independent project, not made, sponsored or endorsed by Mozilla. Neither is Hadi VPN.
  "Firefox" and "Mozilla" are trademarks of the Mozilla Foundation; they are used here only to say which
  account the mode signs in with.

The complete corresponding source (this repository, including `arman-core/`) must be offered with every
APK you distribute (GPL-3.0 §6). Publishing this repository next to your releases does that.

## Other components

- Xray-core (MPL-2.0) through AndroidLibXrayLite's `libv2ray.aar` (LGPL-3.0), downloaded at build time.
- Go modules used by Arman's core: see `arman-core/go.mod` (BSD/MIT/Apache-2.0 licences; sing-tun and
  gVisor-related modules are GPL-compatible).
- Vazirmatn font (SIL Open Font License 1.1), `app/src/main/assets/fonts/Vazirmatn-OFL.txt`.
- Jetpack Compose / AndroidX (Apache-2.0).
