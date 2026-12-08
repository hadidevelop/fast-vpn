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

    const val STATUS_INTERVAL_MS = 1_000L
    const val RECONNECT_MIN_MS = 3_000L
    const val RECONNECT_MAX_MS = 60_000L

    const val SOURCE_URL = BuildConfig.SOURCE_URL
}
