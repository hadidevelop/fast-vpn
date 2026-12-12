Fast VPN 3.13.0 (versionCode 1019) - work log
================================================

Goal of 3.13.0: DNS tunnel by resolver IP
-----------------------------------------
[x] core/internal/dnstt: Probe (dnstt poll under the zone, valid TXT answer),
    Exchange over udp/DoH/DoT, Options.Resolvers/Parallel/MTU, Plans():
    several UDP resolvers at once (multiUDPConn, round robin, a resolver
    answering under 25% is skipped), then each resolver alone.
    mobile/paths.go openDnstt tries the plans in turn within dnsttTime.
    Checked locally against a real dnstt-server (multi plan with a dead
    resolver, single plan fallback, 34 KB echo through SOCKS).
[x] core/internal/dnsscan + POST /api/mobile/dnsscan (NDJSON like cfscan):
    seeds iran, iran_ranges, public; user lines with CIDR and a.b.c.x;
    plain A query test and dnstt test; sorted tunnel-ok then time.
[x] app: DnsTunnel.kt (links dnstt://, slipnet:// type dnstt, dnst:// dnstt
    with socks backend; resolver normalize/sort/fallback), AppSettings
    tunnelProfiles/tunnelDefault/dnsResolvers/dnsParallel (3.12 server
    migrated), ModeRequest sends resolvers + parallel, DNS screen rebuilt
    (ui/DnsScreen.kt, ui/DnsState.kt). Tests: DnsTunnelTest.
[x] server/dnstt-setup.sh + server/README.md (fa/en).
[x] CI green on 0bb3eca (run 48945849996).

Not done / ideas (3.13)
- Not tested inside Iran or on a phone; the seed list of Iranian resolvers
  and ranges is a starting point, the scan decides what works.
- NoizDNS, VayDNS, Slipstream and SSH-backed links are refused with a
  message (different wire formats or backends).
- The scanner's tunnel test includes the server's up-to-1 s poll hold;
  tunnel_ms is for ranking only.

Fast VPN 3.12.1 (versionCode 1018)
----------------------------------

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
[x] core/mobile/chain.go: Hops list, any-to-any (2..5 hops), each mode once,
    Direct only first, WARP only first or after MASQUE (needs UDP), dnstt
    after another hop only with DoH/DoT. Firefox engine as a hop: first
    (daemon DialShared) or inner (daemon upstream proxy set to a loopback
    SOCKS5 into the previous hop: internal/service/chain_upstream.go, a
    leftover one is cleared at start). MASQUE as inner hop runs HTTP/2
    through the previous hop (masque.Engine.DialTCP). SSH and dnstt got Dial
    hooks. Old {"outer": ...} requests still work. Tests: TestChainMatrix.
[x] app: chain builder in Settings (add/move/remove, validity shown),
    AppSettings.chainHops (migrates 3.11's inner/outer), ModeRequest sends
    {"chain":{"hops":[...]}} with mode "chain", Home shows "A <- B <- C".
    ChainRules in Chain.kt mirrors the core rules. Tests: ChainTest.
[x] app: Connect with one IP (IpConnect.kt, Settings card): MASQUE/WARP
    ranges fix the gateway (masque_endpoint / warp_endpoint); other IPs go
    through cfscan apply on the chosen CDN Xray config. Tests: IpConnectTest.
[x] Xray links: XHTTP "extra" JSON merged into xhttpSettings (xmux etc.).
[x] version 3.12.0 / 1017, release-notes/3.12.0.md, docs/RESEARCH.md
[x] Share links: fm (finalmask), ech, pqv, vmess pcs/vcn/extra. Test: TestCurrentIranLinks.
[x] aether:// links (AetherLink in IpConnect.kt): MASQUE/WARP + gateway + SNI +
    transport, psiphon=chain -> chain [MASQUE, PSIPHON]. Import and IP field.
[x] MASQUE auto SNIs: gemini.google.com, speedtest.net, tgju.org added.
[x] Chain smoke tests on CI runner: masque>psiphon, masque>warp>psiphon,
    warp>xray, psiphon>masque, xray>psiphon, direct>xray all PASS (run 48851419260).
[x] Prerelease dev-3.12.0-1 (commit faa34c2) with armv7/arm64/universal APKs.
[x] CI: native downloads retry with backoff (curl --retry 5 --retry-all-errors,
    then up to four tries with growing waits), GitHub hosts get the workflow
    token, downloads and Android Psiphon builds kept in actions/cache and
    reused only when the checksum still matches (the 429 on "Fetch Tor and
    Xray, build Psiphon" in run 48851419260). The 429 came from Maven
    Central (tor-android aar), seen again on the first v3.12.1 tag run:
    the aar now also comes from Google's Maven Central mirror and
    repo.maven.apache.org, each copy checked against the same SHA-256, and
    every curl has a time limit.
[x] CI green on 675af6e (run 48861132373: build, smoke, android-smoke).
[x] Per-hop Xray config: each Xray hop of a chain picks one of the saved
    configs (default: the config chosen on the Xray screen); Xray may be in
    a chain more than once (core hopXray, app ChainRules.alignXray/xrayFor,
    stored in the private prefs as chain_xray). Tests: TestHopXray, ChainTest.
[x] UDP through chains: a chain whose innermost hop is MASQUE or WARP
    carries UDP (QUIC, games, calls) through that tunnel (chainPath.DialUDP,
    names looked up through the tunnel). Chains ending in Xray, Psiphon,
    Tor, dnstt, SSH or Direct stay TCP: UDP is refused and apps fall back
    to TCP; DNS is answered by the core as before. Test: TestChainUDP.
[x] AmneziaWG (core/internal/awg on amneziawg-go v0.2.19, MIT): its own mode
    (stream mode in the core, UDP carried) and a chain hop (first, or right
    after MASQUE or WARP). Imports the standard .conf: Jc, Jmin, Jmax, S1,
    S2, H1-H4, also S3, S4, I1-I5 of AWG 1.5; plain WireGuard works too.
    Server name looked up through the previous hop inside a chain.
    Tests: internal/awg (parse, in-process server handshake and TCP echo
    with junk/padding/headers), TestChainAwgRules, AwgConfTest.
[x] Version 3.12.1 (1018): items above changed after the 3.12.0 prerelease
    (dev-3.12.0-1, 1017), so the release gets a higher versionCode and
    upgrades both 3.11 and the prerelease. release-notes/3.12.1.md.
[x] CI green on bc9e218 (run 48863938730: build with lint and unit tests,
    smoke, android-smoke).
[x] dev merged into main (fast-forward), tag v3.12.1 publishes the release.

Not done / ideas
----------------
- Not tested inside Iran. Chains were checked by unit tests only; a real
  connect of each pair needs a phone (CI smoke tests cover single modes).
- Chains not ending in MASQUE or WARP are TCP only (UDP other than DNS is
  refused, apps fall back to TCP). UDP through an Xray last hop would need
  the SOCKS5 UDP ASSOCIATE of Xray's inbound (udp is off there now).
- AM Tunnel's own DNS tunnel servers (SuperDNS, FastDNS, PDOQ) are closed
  source and run by its developer; not reusable, skipped. Fast VPN's DNS
  tunnel needs the user's own dnstt server.
- AmneziaWG is not in Auto (it needs the user's own server); Suggest offers
  it after a failure when a config is saved.
- AmneziaWG 2.0 (amneziawg-go v3, H1-H4 ranges) not used yet: v0.2.19 keeps
  the dependency set small.

Build
-----
CI (.github/workflows/build-apk.yml) builds signed APKs on every push to main
or dev (release key from repository secrets); a v* tag also publishes a release.
Local:
  ANDROID_NDK_HOME=... scripts/build-core.sh armeabi-v7a arm64-v8a x86_64
  ANDROID_NDK_HOME=... scripts/fetch-natives.sh
  FASTVPN_KEYSTORE_FILE=... FASTVPN_KEYSTORE_PASSWORD=... gradle lint assembleRelease
Core checks on any host: cd core && go vet -tags with_gvisor ./... && go test -tags with_gvisor ./...
