package com.fastvpn.app

import org.json.JSONArray
import org.json.JSONObject

object XrayConfig {
    const val TAG_PROXY = "proxy"
    const val TAG_DIRECT = "direct"
    private const val TAG_BLOCK = "block"
    private const val TAG_DNS_OUT = "dns-out"
    private const val TAG_TUN = "tun"

    fun forDelayTest(s: VlessServer): String = JSONObject()
        .put("log", JSONObject().put("loglevel", "warning"))
        .put("outbounds", JSONArray().put(proxyOutbound(s)))
        .toString()

    fun forTun(s: VlessServer): String = build(proxyOutbound(s))

    fun forEngine(host: String, port: Int, user: String, pass: String): String {
        val settings = JSONObject().put("address", host).put("port", port).put("level", 8)
        if (user.isNotEmpty()) settings.put("user", user).put("pass", pass)
        return build(JSONObject().put("tag", TAG_PROXY).put("protocol", "socks").put("settings", settings))
    }

    private fun build(proxy: JSONObject): String {
        val bypassIran = AppSettings.value.bypassIran
        val iranDomains = JSONArray().put("geosite:category-ir").put("domain:ir")

        val dnsServers = JSONArray()
        if (bypassIran) {
            dnsServers.put(
                JSONObject()
                    .put("address", "localhost")
                    .put("domains", iranDomains)
                    .put("skipFallback", true)
            )
        }
        dnsServers.put(Config.REMOTE_DNS)

        val rules = JSONArray()

        rules.put(
            JSONObject()
                .put("inboundTag", JSONArray().put(TAG_TUN))
                .put("port", "53")
                .put("outboundTag", TAG_DNS_OUT)
        )

        rules.put(
            JSONObject()
                .put("network", "udp")
                .put("port", "443")
                .put("outboundTag", TAG_BLOCK)
        )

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
