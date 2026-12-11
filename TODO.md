Fast VPN 3.12.0 (versionCode 1017) - work log
================================================

Branch: dev. main stays at the last clean release (3.11.0) until dev builds clean in CI.

Goal of 3.12.0
--------------
1. Generic chain builder: any method as any hop, two or more hops, each hop
   reached through the one before it (local SOCKS5 with a random login, or the
   tunnel's own dialer). Firefox engine included. Single hop stays the default.
2. Connect by IP: the user types or picks one IP (from the scanners) and connects
   with no server of their own (WARP WireGuard, WARP MASQUE, or a CDN config).
3. Scanner results applied to a selected config (address replaced, SNI/Host kept).
4. Speed defaults (XHTTP xmux, fragment, MTU, lowest-ping auto select).
5. Research notes: docs/RESEARCH.md.

Status
------
[x] Baseline: dev branched from main 3.11.0 (055bd74). CI also builds dev pushes.
[ ] core/mobile/chain.go: hop list (Hops), any-to-any rules, Firefox as hop
[ ] app: chain builder (AppSettings, ModeRequest, Settings screen, Home label)
[ ] app: Connect by IP
[ ] speed defaults review
[ ] version 3.12.0 / 1017, release notes (fa + en)
[ ] CI green on dev, prerelease with armv7 APK, merge to main

Build
-----
CI (.github/workflows/build-apk.yml) builds signed APKs on every push to main
or dev (release key from repository secrets); a v* tag also publishes a release.
Local:
  ANDROID_NDK_HOME=... scripts/build-core.sh armeabi-v7a arm64-v8a x86_64
  ANDROID_NDK_HOME=... scripts/fetch-natives.sh
  FASTVPN_KEYSTORE_FILE=... FASTVPN_KEYSTORE_PASSWORD=... gradle lint assembleRelease
Core checks on any host: cd core && go vet -tags with_gvisor ./... && go test -tags with_gvisor ./...
