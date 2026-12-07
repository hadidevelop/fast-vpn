package com.hark.vpn

import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds Xray-core JSON configs. Field names were checked against Xray-core
 * infra/conf at commit 676eaf66f8f0 (the one compiled into libv2ray.aar v26.12.2):
 *  - tun inbound: infra/conf/tun.go (name, mtu, userLevel); the fd comes from startLoop(config, fd)
 *  - VLESS outbound: infra/conf/vless.go (flat address/port/id/encryption/flow)
 *  - ws: transport_method.go (host, path; "?ed=2560" in path is parsed into early data)
 *  - TLS fragment: streamSettings.finalmask.tcp[{type:"fragment"}] (transport_finalmask.go).
 *    "fragment" inside a freedom outbound still works in this version but is deprecated in favour of finalmask.
 *  - "allowInsecure" is REMOVED in this version (config error) and is therefore never emitted.
 */
object XrayConfig {

    const val TAG_PROXY = "proxy"
    const val TAG_DIRECT = "direct"
    private const val TAG_BLOCK = "block"
    private const val TAG_DNS_OUT = "dns-out"
    private const val TAG_TUN = "tun"

    /** Minimal config for Libv2ray.measureOutboundDelay(): it drops inbounds and uses the first outbound. */
    fun forDelayTest(s: VlessServer): String = JSONObject()
        .put("log", JSONObject().put("loglevel", "warning"))
        .put("outbounds", JSONArray().put(proxyOutbound(s)))
        .toString()

    /** Full config used with CoreController.startLoop(config, tunFd): TUN -> VLESS server. */
    fun forTun(s: VlessServer): String = build(proxyOutbound(s))

    /**
     * Mozilla mode (Arman VPN's engine): TUN -> Xray -> SOCKS5 -> Arman's core.
     * host/port/user/pass are the core's TUN listener (cmd/hadi-core "tun"), the same SOCKS5 listener
     * Arman VPN's own app feeds with hev-socks5-tunnel; it speaks UDP ASSOCIATE too. Xray's sniffing
     * replaces IPs with the sniffed names, so the core sees host names, as it does in Arman VPN.
     * Socks client schema checked against Xray-core infra/conf/socks.go at 676eaf66f8f0 (flat form:
     * address, port, user, pass, level).
     */
    fun forArman(host: String, port: Int, user: String, pass: String): String {
        val settings = JSONObject().put("address", host).put("port", port).put("level", 8)
        if (user.isNotEmpty()) settings.put("user", user).put("pass", pass)
        return build(JSONObject().put("tag", TAG_PROXY).put("protocol", "socks").put("settings", settings))
    }

    private fun build(proxy: JSONObject): String {
        val bypassIran = AppSettings.value.bypassIran
        val iranDomains = JSONArray().put("geosite:category-ir").put("domain:ir")

        val dnsServers = JSONArray()
        if (bypassIran) {
            // Iranian names are resolved by the phone's normal resolver (this app is excluded from the VPN).
            dnsServers.put(
                JSONObject()
                    .put("address", "localhost")
                    .put("domains", iranDomains)
                    .put("skipFallback", true)
            )
        }
        dnsServers.put(Config.REMOTE_DNS)

        val rules = JSONArray()
        // DNS packets that apps send into the tunnel are answered by the core's DNS module.
        rules.put(
            JSONObject()
                .put("inboundTag", JSONArray().put(TAG_TUN))
                .put("port", "53")
                .put("outboundTag", TAG_DNS_OUT)
        )
        // QUIC rarely works through a Worker; blocking it makes apps fall back to TCP immediately.
        rules.put(
            JSONObject()
                .put("network", "udp")
                .put("port", "443")
                .put("outboundTag", TAG_BLOCK)
        )
        // The connectivity/ping test host always goes through the proxy without a DNS lookup first
        // (otherwise IPIfNonMatch would resolve it via DoH and add a second fragmented TLS handshake).
        val testHost = try {
            java.net.URI(Config.TEST_URL).host
        } catch (e: Exception) {
            null
        }
        if (!testHost.isNullOrEmpty()) {
            rules.put(JSONObject().put("domain", JSONArray().put("full:$testHost")).put("outboundTag", TAG_PROXY))
        }
        rules.put(JSONObject().put("ip", JSONArray().put("geoip:private")).put("outboundTag", TAG_DIRECT))
        if (bypassIran) {
            rules.put(JSONObject().put("domain", iranDomains).put("outboundTag", TAG_DIRECT))
            rules.put(JSONObject().put("ip", JSONArray().put("geoip:ir")).put("outboundTag", TAG_DIRECT))
        }
        // Everything else -> first outbound (proxy).

        return JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put(
                "dns", JSONObject()
                    .put("servers", dnsServers)
                    .put("queryStrategy", "UseIPv4")
            )
            .put(
                "inbounds", JSONArray().put(
                    JSONObject()
                        .put("tag", TAG_TUN)
                        .put("protocol", "tun")
                        .put(
                            "settings", JSONObject()
                                .put("name", "xray0")
                                .put("mtu", Config.VPN_MTU)
                                .put("userLevel", 8)
                        )
                        .put(
                            "sniffing", JSONObject()
                                .put("enabled", true)
                                .put("destOverride", JSONArray().put("http").put("tls"))
                        )
                )
            )
            .put(
                "outbounds", JSONArray()
                    .put(proxy)
                    .put(JSONObject().put("tag", TAG_DIRECT).put("protocol", "freedom"))
                    .put(JSONObject().put("tag", TAG_BLOCK).put("protocol", "blackhole"))
                    .put(JSONObject().put("tag", TAG_DNS_OUT).put("protocol", "dns"))
            )
            .put(
                "routing", JSONObject()
                    .put("domainStrategy", "IPIfNonMatch")
                    .put("rules", rules)
            )
            // Outbound traffic counters, read by CoreController.queryAllOutboundTrafficStats() for the speed display
            // (app/stats + policy.system.statsOutbound*, same keys v2rayNG uses).
            .put("stats", JSONObject())
            .put(
                "policy", JSONObject()
                    .put(
                        "system", JSONObject()
                            .put("statsOutboundUplink", true)
                            .put("statsOutboundDownlink", true)
                    )
                    .put(
                    "levels", JSONObject().put(
                        "8", JSONObject()
                            .put("handshake", 4)
                            .put("connIdle", 300)
                            .put("uplinkOnly", 1)
                            .put("downlinkOnly", 1)
                    )
                )
            )
            .toString()
    }

    private fun proxyOutbound(s: VlessServer): JSONObject {
        val settings = JSONObject()
            .put("address", s.address)
            .put("port", s.port)
            .put("id", s.uuid)
            .put("encryption", "none")
            .put("level", 8)
        if (s.flow.isNotEmpty()) settings.put("flow", s.flow)

        val stream = JSONObject().put("network", s.network).put("security", s.security)

        if (s.security == "tls") {
            val tls = JSONObject()
                .put("serverName", s.sni)
                .put("fingerprint", s.fingerprint)
            // WebSocket needs HTTP/1.1; h2 in ALPN breaks the WS upgrade on Cloudflare.
            val alpn = if (s.network == "ws") listOf("http/1.1") else s.alpn
            if (alpn.isNotEmpty()) tls.put("alpn", JSONArray(alpn))
            stream.put("tlsSettings", tls)

            if (AppSettings.value.fragment) {
                stream.put(
                    "finalmask", JSONObject().put(
                        "tcp", JSONArray().put(
                            JSONObject()
                                .put("type", "fragment")
                                .put(
                                    "settings", JSONObject()
                                        .put("packets", Config.FRAGMENT_PACKETS)
                                        .put("length", Config.FRAGMENT_LENGTH)
                                        .put("delay", Config.FRAGMENT_INTERVAL)
                                        .apply {
                                            if (Config.FRAGMENT_MAX_SPLIT.isNotEmpty()) put("maxSplit", Config.FRAGMENT_MAX_SPLIT)
                                        }
                                )
                        )
                    )
                )
            }
        }

        if (s.network == "ws") {
            val ws = JSONObject().put("path", s.path)
            val host = s.host.ifBlank { if (s.security == "tls") s.sni else "" }
            if (host.isNotEmpty()) ws.put("host", host)
            stream.put("wsSettings", ws)
        }

        return JSONObject()
            .put("tag", TAG_PROXY)
            .put("protocol", "vless")
            .put("settings", settings)
            .put("streamSettings", stream)
    }
}
