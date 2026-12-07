package com.hark.vpn

/**
 * The ONLY file you normally need to edit.
 *
 * SUB_URL must return a base64-encoded list of vless:// links (one per line),
 * e.g. the /sub/<UUID> endpoint of your Cloudflare Worker.
 */
object Config {

    /** Subscription URL. Replace <worker> and <UUID> with your own values. */
    const val SUB_URL = "https://hark-vpn.clintgit.workers.dev/sub/6c702499-f2b1-4898-b3a8-30da33b30c58"

    /**
     * Optional: vless:// links baked into the APK. They are used together with the
     * subscription, and on their own when the subscription cannot be downloaded and
     * there is no cached copy yet (e.g. the very first launch while workers.dev is blocked).
     * Example: listOf("vless://UUID@1.2.3.4:443?encryption=none&security=tls&sni=x.workers.dev&type=ws&host=x.workers.dev&path=%2F%3Fed%3D2560#Backup")
     */
    val FALLBACK_LINKS: List<String> = listOf(
        "vless://6c702499-f2b1-4898-b3a8-30da33b30c58@www.speedtest.net:443?encryption=none&security=tls&sni=hark-vpn.clintgit.workers.dev&fp=chrome&alpn=http%2F1.1&type=ws&host=hark-vpn.clintgit.workers.dev&path=%2F%3Fed%3D2560#Backup-1",
        "vless://6c702499-f2b1-4898-b3a8-30da33b30c58@icook.hk:443?encryption=none&security=tls&sni=hark-vpn.clintgit.workers.dev&fp=chrome&alpn=http%2F1.1&type=ws&host=hark-vpn.clintgit.workers.dev&path=%2F%3Fed%3D2560#Backup-2",
        "vless://6c702499-f2b1-4898-b3a8-30da33b30c58@time.is:443?encryption=none&security=tls&sni=hark-vpn.clintgit.workers.dev&fp=chrome&alpn=http%2F1.1&type=ws&host=hark-vpn.clintgit.workers.dev&path=%2F%3Fed%3D2560#Backup-3",
        "vless://6c702499-f2b1-4898-b3a8-30da33b30c58@www.visa.com:443?encryption=none&security=tls&sni=hark-vpn.clintgit.workers.dev&fp=chrome&alpn=http%2F1.1&type=ws&host=hark-vpn.clintgit.workers.dev&path=%2F%3Fed%3D2560#Backup-4",
        "vless://6c702499-f2b1-4898-b3a8-30da33b30c58@104.16.0.1:443?encryption=none&security=tls&sni=hark-vpn.clintgit.workers.dev&fp=chrome&alpn=http%2F1.1&type=ws&host=hark-vpn.clintgit.workers.dev&path=%2F%3Fed%3D2560#Backup-5",
        "vless://6c702499-f2b1-4898-b3a8-30da33b30c58@172.66.0.1:443?encryption=none&security=tls&sni=hark-vpn.clintgit.workers.dev&fp=chrome&alpn=http%2F1.1&type=ws&host=hark-vpn.clintgit.workers.dev&path=%2F%3Fed%3D2560#Backup-6"
    )

    /** URL used for the real-delay test through each server (must return 204 or 200). */
    const val TEST_URL = "https://www.gstatic.com/generate_204"

    /** A connection that cannot pass traffic within this time is abandoned and the next server is tried. */
    const val CONNECT_TIMEOUT_MS = 8_000L

    /** Upper bound for the pre-connect delay test of a single server. */
    const val SERVER_TEST_TIMEOUT_MS = 10_000L

    /** Timeout for downloading the subscription. */
    const val SUB_FETCH_TIMEOUT_MS = 10_000

    /** How many servers are delay-tested at the same time. */
    const val MAX_PARALLEL_TESTS = 6

    /** How many of the fastest servers are kept as connect / fail-over candidates. */
    const val MAX_CANDIDATES = 8

    /** While connected, the ping is re-measured this often. */
    const val PING_INTERVAL_MS = 15_000L

    /** After this many failed pings in a row, switch to the next server. */
    const val PING_FAILS_BEFORE_SWITCH = 3

    // ---- TLS ClientHello fragmentation (anti-DPI) ----
    const val FRAGMENT_ENABLED = true
    const val FRAGMENT_PACKETS = "tlshello"
    const val FRAGMENT_LENGTH = "50-100"
    const val FRAGMENT_INTERVAL = "10-20"
    /**
     * Optional cap on the number of pieces, e.g. "10" (empty = no cap).
     * Measured with this exact core: length 10-20 / interval 10-20 adds ~2 s to EVERY new proxied TLS
     * connection (a ~2 KB Chrome ClientHello becomes ~120 pieces). If browsing feels slow, try
     * FRAGMENT_LENGTH = "50-100" (v2rayNG's default, ~0.25 s) or set a cap here.
     */
    const val FRAGMENT_MAX_SPLIT = ""

    /** Send Iranian sites (geosite:category-ir, *.ir, geoip:ir) and LAN directly, not through the tunnel. */
    const val BYPASS_IRAN = true

    /** DNS-over-HTTPS server used for everything that goes through the tunnel. Not a Cloudflare IP on purpose:
     *  a Cloudflare Worker cannot open sockets to Cloudflare's own IPs. */
    const val REMOTE_DNS = "https://8.8.8.8/dns-query"

    // ---- VPN interface ----
    const val VPN_ADDRESS = "10.10.14.1"
    const val VPN_PREFIX = 30
    /** DNS server announced to Android. Its queries are intercepted inside the core, so any public IP works. */
    const val VPN_DNS = "8.8.8.8"
    const val VPN_MTU = 1500
    /** Also capture IPv6 so it cannot bypass the tunnel. */
    const val CAPTURE_IPV6 = true
    const val VPN_ADDRESS_V6 = "fc00::10:10:14:1"
}
