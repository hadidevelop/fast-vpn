# What was verified (HaDi VPN 2.0, Dec 2026)

Build machine: Linux **arm64** sandbox (no Android device, no emulator). GitHub Actions runs on x86_64, where
the NDK and aapt2 run natively.

## Verified

| Item | How |
|---|---|
| Arman core launcher compiles | `go build ./cmd/hadi-core` (Go 1.27.4, linux/arm64) |
| Arman core works end to end on Linux | Ran the launcher; stdin protocol (`ping`, `state`, `speed`, `on`, `tun`, `untun`, `quit`) answered; dashboard API with the local token answered `/api/status`, `/api/accounts`, `/api/settings`; **`/api/locations` returned Mozilla's live server list**; `POST /api/signin` reached Firefox Accounts and came back with a real `need_captcha` step (image), proving the sign-in path is live; `tun` opened the core's SOCKS5 TUN listener with a login |
| Android core binaries | `scripts/build-arman-core.sh` built `libarmancore.so` for arm64-v8a, armeabi-v7a, x86_64, x86 (`GOOS=android`, cgo, API 24, NDK r27c sysroot; `HOST_CLANG=1` because the NDK has no Linux-arm64 binaries). `file` reports "pie executable … interpreter /system/bin/linker64, for Android 24". The 16 KB page-size flag was added afterwards; see "Not verified" |
| No private module needed | Arman's private "build profile" only swaps in a different `internal/evasion` profile (extra relay authorisation, spare addresses, WARP tunnels). The open-source core builds and runs without it (profile `base`, as the log shows) |
| Kotlin + Compose compile | `gradle :app:assembleRelease` with **AGP 9.5.3, Gradle 9.9.3, Kotlin 2.4.21, compileSdk 37.2, targetSdk 37, Compose BOM 2026.11.01**: all 5 APKs built (arm64, armv7, x86, x86_64, universal). Resource linking used Google's own aapt2 9.5.3 run under qemu-x86_64, because there is no arm64 Linux build of aapt2 |
| APK content | `aapt2 dump badging`: package com.hark.vpn, label "HaDi VPN", targetSdk 37, permissions only INTERNET, ACCESS_NETWORK_STATE, FOREGROUND_SERVICE, FOREGROUND_SERVICE_SPECIAL_USE, POST_NOTIFICATIONS (plus AndroidX's own signature-level DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION). Each ABI APK carries `libarmancore.so` and `libgojni.so` (Xray) |
| Release signing path | Built with a throw-away PKCS12 key passed as HADI_* environment variables (what CI does from the secrets); `apksigner verify --print-certs` shows that key (see the report). Without the variables the build falls back to the debug key |
| Xray SOCKS outbound schema | Checked against Xray-core `infra/conf/socks.go` at the commit inside libv2ray v26.12.2 (flat `address/port/user/pass`) |

## Not verified

- **Nothing ran on a phone.** The VPN, the TUN → Xray → SOCKS → Arman chain, the animations and the RTL layout were not exercised at runtime, and there are no screenshots. Install the CI APK and test.
- **targetSdk 37 runtime behaviour** (Android 17) was not tested on a device.
- The GitHub Actions workflow itself was not run (no Actions access from here). Each step mirrors one that ran locally, but the runner may differ: sdkmanager package names, the NDK path and the action versions.
- The Go binaries were rebuilt with `-z max-page-size=16384` after the APK build above. Alignment was checked with readelf (see the report); behaviour on a 16 KB-page device was not tested.
- A real Firefox-account sign-in to completion (it needs a real account and email code), and an actual Mozilla tunnel.
