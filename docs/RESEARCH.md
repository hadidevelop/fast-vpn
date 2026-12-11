# Circumvention in Iran: notes for 3.12.0

Written December 2026 from public sources. Nothing here was tested from inside
Iran; the app's own smoke tests run on GitHub's runners and an emulator, not on
Iranian networks.

## What the sources say works

| Method | Status reported | In Fast VPN |
| --- | --- | --- |
| VLESS + Reality (Vision) | Works where the server's IP is not blocked; best success rate in HopFox's Nov 2026 sample | Xray mode (import links) |
| VLESS/VMess/Trojan + XHTTP behind a CDN (Cloudflare, also Vercel, Netlify, Fastly fronting) | The main answer to IP and SNI whitelists; CDN IP and fronted SNI are hard to block | Xray mode; XHTTP `extra` (xmux, padding, download split) now honoured |
| TLS ClientHello fragment + UDP noise ("Serverless for Iran") | Works for many sites with no server; needed in front of most TLS configs on Irancell | Direct mode; fragment switch for every Xray config |
| Cloudflare WARP over MASQUE (HTTP/2 with fragment, HTTP/3 with noise), SNI set to a whitelisted name | Active topic in the Iranian Xray group in Nov/Dec 2026 (masque-h2 with names such as chatgpt.com) | MASQUE mode (own MASQUE client), Connect with one IP |
| WARP WireGuard with noise / endpoint scanning (warp-plus, Hiddify) | Works where UDP is not cut | WARP mode with endpoint scan, WARP inside MASQUE |
| Hysteria 2 (with port hopping) | Works where UDP is not throttled | Xray mode (hy2:// links) |
| AmneziaWG | Works where UDP is not cut | Not added (needs the user's own AmneziaWG server; not in Xray) |
| DNS tunnels (dnstt, Xray XDNS, slipstream) | The only thing that worked during full international shutdowns | dnstt mode (own server); XDNS configs through Xray if the link carries them |
| Psiphon, Tor (Snowflake, WebTunnel, obfs4, meek) | Slow fallbacks; Psiphon often works when nothing else does | Psiphon and Tor modes |
| TLS spoof / SNI TTL tricks | Reported blocked in Iran by May 2026 | Not added |

Against full shutdowns or mobile whitelists (international link cut), no
protocol helps; only DNS tunnels through the operator's own resolvers were
reported to pass at times.

## From the Project XHTTP group (messages of 2 to 11 December 2026)

- VLESS + XHTTP + Reality (modes auto and packet-up, fp=chrome) is the most
  recommended self-hosted setup; plain TCP Reality gets dropped by DPI on some
  links (TCI/Mokhaberat), XHTTP or gRPC Reality do not.
- Many shared links carry XHTTP `extra` (xPaddingBytes "100-1000", mode);
  3.12.0 reads it.
- XHTTP behind CDNs other than Cloudflare (BunnyCDN b-cdn.net, Gcore) and with
  pinned certificates (pcs=) appear often.
- WARP over MASQUE (h2) with SNI chatgpt.com was the popular free route; by
  9 to 10 December users report that name blocked and MASQUE slower, and change
  the SNI (Google-hosted names reported working). Fast VPN's MASQUE SNI is a
  setting, and Auto tries several names.
- Chains people use: WARP then Psiphon (exit outside sanctions), MASQUE then a
  small SOCKS abroad then MASQUE again. Both are possible with the 3.12 chain
  builder (the SOCKS step as an Xray socks:// config).
- UDP noise (finalmask) on mKCP/XHTTP configs and TLS fragment + fingerprint
  settings are traded as working values; Fast VPN's fragment variants A/B come
  from the same Serverless-for-Iran values.
- AM Tunnel's Fast DNS mode is reported working on MCI (Hamrah-e Aval).

## Connect with one IP (AM Tunnel)

AM Tunnel (APNA Tunnel, Pakistan; Play IDs app.vpn.amtunnellite and
app.vpn.amtunnelpro) is used in Iran mostly through its SuperDNS, FastDNS and
PDOQ modes: DNS tunnels where the user types only a resolver IP
(udp://217.218.26.77 and similar). The tunnel servers are the app's own and
closed. Fast VPN cannot reuse them. The equivalent here is Connect with one IP:
a Cloudflare MASQUE gateway (162.159.197-199.x) or WARP endpoint
(162.159.192-195.x, 188.114.96-99.x) connects with no server of the user's own;
any other IP is used as a clean CDN IP for the chosen Xray config. A DNS tunnel
still needs the user's own dnstt server.

## Psiphon

psiphon-tunnel-core is GPL-3.0, compatible with this app. Fast VPN already
ships its ConsoleClient (since 3.9) with the generic all-F
PropagationChannelId/SponsorId and Psiphon's public server list key, as other
open clients do. These IDs were not issued to Fast VPN by Psiphon Inc.; for an
official channel, ask sponsor@psiphon.ca. Psiphon can be any hop of a chain.

## MASQUE clients

Open WARP-MASQUE clients: usque (Diniboy1123/usque), Xray-core's MASQUE
outbound (2026), Hiddify's. Fast VPN uses its own Go client
(core/internal/masque, connect-ip over HTTP/2 and HTTP/3).

## Sources

- Project X channel: https://t.me/s/projectXtls (posts 1464, 1616, 2072, 2729, 3069)
- Iranian Xray group: https://t.me/projectXhttp (read in Telegram Web on 11 Dec 2026; the public preview is off)
- Serverless for Iran: https://github.com/XTLS/Xray-examples/blob/main/Serverless-for-Iran/README.md
- Patt's channel summary: https://list.tg/fa/channel/patt_channel_x
- Xray WARP and MASQUE: https://xtls.github.io/en/document/level-2/warp.html
- Hiddify 5 and 6 notes: https://github.com/hiddify/hiddify-app/discussions/2487 and /2799
- HopFox data (Nov 2026): https://krakobit.com/articles/vpn-protocols-iran-china-russia-hopfox-data-2026/
- Protocol timeline: https://0xahp.github.io/tunnel-atlas/timeline.html
- AM Tunnel in Iran: https://filtershekan.sbs/Resilient_DNS/ and https://pts-project.org/blog/analysis-of-apna-tunnel-lite-v27/
- Psiphon: https://github.com/Psiphon-Labs/psiphon-tunnel-core and https://pub.dev/packages/psiphon_mobileproxy
