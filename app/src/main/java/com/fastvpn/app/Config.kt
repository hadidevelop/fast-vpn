package com.fastvpn.app

object Config {
    const val SUB_URL = "https://hark-vpn.clintgit.workers.dev/sub/6c702499-f2b1-4898-b3a8-30da33b30c58"

    val FALLBACK_LINKS: List<String> = listOf(
        "vless://6c702499-f2b1-4898-b3a8-30da33b30c58@www.speedtest.net:443?encryption=none&security=tls&sni=hark-vpn.clintgit.workers.dev&fp=chrome&alpn=http%2F1.1&type=ws&host=hark-vpn.clintgit.workers.dev&path=%2F%3Fed%3D2560#Backup-1",
        "vless://6c702499-f2b1-4898-b3a8-30da33b30c58@icook.hk:443?encryption=none&security=tls&sni=hark-vpn.clintgit.workers.dev&fp=chrome&alpn=http%2F1.1&type=ws&host=hark-vpn.clintgit.workers.dev&path=%2F%3Fed%3D2560#Backup-2",
        "vless://6c702499-f2b1-4898-b3a8-30da33b30c58@time.is:443?encryption=none&security=tls&sni=hark-vpn.clintgit.workers.dev&fp=chrome&alpn=http%2F1.1&type=ws&host=hark-vpn.clintgit.workers.dev&path=%2F%3Fed%3D2560#Backup-3",
        "vless://6c702499-f2b1-4898-b3a8-30da33b30c58@www.visa.com:443?encryption=none&security=tls&sni=hark-vpn.clintgit.workers.dev&fp=chrome&alpn=http%2F1.1&type=ws&host=hark-vpn.clintgit.workers.dev&path=%2F%3Fed%3D2560#Backup-4",
        "vless://6c702499-f2b1-4898-b3a8-30da33b30c58@104.16.0.1:443?encryption=none&security=tls&sni=hark-vpn.clintgit.workers.dev&fp=chrome&alpn=http%2F1.1&type=ws&host=hark-vpn.clintgit.workers.dev&path=%2F%3Fed%3D2560#Backup-5",
        "vless://6c702499-f2b1-4898-b3a8-30da33b30c58@172.66.0.1:443?encryption=none&security=tls&sni=hark-vpn.clintgit.workers.dev&fp=chrome&alpn=http%2F1.1&type=ws&host=hark-vpn.clintgit.workers.dev&path=%2F%3Fed%3D2560#Backup-6"
    )

    const val TEST_URL = "https://www.gstatic.com/generate_204"

    const val CONNECT_TIMEOUT_MS = 8_000L

    const val SERVER_TEST_TIMEOUT_MS = 10_000L

    const val SUB_FETCH_TIMEOUT_MS = 10_000

    const val MAX_PARALLEL_TESTS = 6

    const val MAX_CANDIDATES = 8

    const val PING_INTERVAL_MS = 15_000L

    const val PING_FAILS_BEFORE_SWITCH = 3

    const val FRAGMENT_ENABLED = true
    const val FRAGMENT_PACKETS = "tlshello"
    const val FRAGMENT_LENGTH = "50-100"
    const val FRAGMENT_INTERVAL = "10-20"

    const val FRAGMENT_MAX_SPLIT = ""

    const val BYPASS_IRAN = true

    const val REMOTE_DNS = "https://8.8.8.8/dns-query"

    const val VPN_ADDRESS = "10.10.14.1"
    const val VPN_PREFIX = 30

    const val VPN_DNS = "8.8.8.8"
    const val VPN_MTU = 1500

    const val CAPTURE_IPV6 = true
    const val VPN_ADDRESS_V6 = "fc00::10:10:14:1"
}
