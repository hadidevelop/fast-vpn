package com.fastvpn.app

object Config {
    // The VPN interface. The core's fake DNS answers at VPN_DNS (Firefox
    // mode); every query to port 53 is taken by the core anyway.
    const val VPN_ADDRESS = "172.19.0.1"
    const val VPN_PREFIX = 30
    const val VPN_DNS = "172.19.0.2"
    const val VPN_ADDRESS_V6 = "fdfe:dcba:9876::1"
    const val VPN_PREFIX_V6 = 126

    // WARP mode asks Cloudflare's resolver, through WARP.
    val WARP_DNS = listOf("1.1.1.1", "1.0.0.1")

    const val MTU_FIREFOX = 1500
    const val MTU_WARP = 1280

    // MASQUE: the TLS name sent by default and the ones offered.
    const val MASQUE_SNI = "chatgpt.com"
    val MASQUE_SNIS = listOf("chatgpt.com", "consumer-masque.cloudflareclient.com", "discord.com", "www.bing.com")

    const val SHARE_PORT = 10808

    // The free lists that were on by default before 3.9; now public
    // subscriptions the user turns on (AppSettings.migrateSubs).
    val FREE_SUBS = listOf(
        "https://raw.githubusercontent.com/drmikecrypto/PulseConfigs/main/top5_iran.txt",
        "https://raw.githubusercontent.com/drmikecrypto/PulseConfigs/main/verified/configs_base64.txt",
    )

    // Public subscriptions: lists of free configs collected by third parties
    // and published on GitHub, updated every day (checked for 3.9.0 on
    // 2026-12-09: each answered with working links and had a commit that
    // day). Off until the user turns one on, after a warning: the servers
    // are unknown, with no privacy promise. Fetched over HTTPS like the
    // user's own subscriptions.
    data class PublicSub(val id: String, val name: String, val url: String)

    val PUBLIC_SUBS = listOf(
        PublicSub("pulse_top", "PulseConfigs · Iran top", FREE_SUBS[0]),
        PublicSub("pulse_verified", "PulseConfigs · verified", FREE_SUBS[1]),
        PublicSub("barry_far", "barry-far/V2ray-Config", "https://raw.githubusercontent.com/barry-far/V2ray-Config/main/Sub1.txt"),
        PublicSub("mahdibland", "mahdibland/V2RayAggregator", "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/Eternity"),
        PublicSub("matinghanbari", "MatinGhanbari/v2ray-configs", "https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/v2ray/subs/sub1.txt"),
    )

    // Psiphon exit countries offered; "" is the best one.
    val PSIPHON_REGIONS = listOf("", "DE", "NL", "GB", "FR", "US", "CA", "SG", "JP")

    // dnstt: the resolver used when the user sets none.
    const val DNSTT_RESOLVER = "udp://8.8.8.8:53"

    // dnstt resolvers offered with one tap: public ones, then Iranian
    // public resolvers, which answer when foreign DNS is blocked (they
    // still have to reach the dnstt server's name server abroad).
    data class Resolver(val address: String, val note: Int)

    val DNSTT_RESOLVERS = listOf(
        Resolver("udp://8.8.8.8:53", R.string.dnstt_r_google),
        Resolver("udp://1.1.1.1:53", R.string.dnstt_r_cloudflare),
        Resolver("udp://9.9.9.9:53", R.string.dnstt_r_quad9),
        Resolver("https://dns.google/dns-query", R.string.dnstt_r_doh),
        Resolver("tls://dns.google:853", R.string.dnstt_r_dot),
        Resolver("udp://178.22.122.100:53", R.string.dnstt_r_shecan),
        Resolver("udp://78.157.42.100:53", R.string.dnstt_r_electro),
    )

    const val STATUS_INTERVAL_MS = 1_000L
    const val RECONNECT_MIN_MS = 3_000L
    const val RECONNECT_MAX_MS = 60_000L

    const val SOURCE_URL = BuildConfig.SOURCE_URL
}
