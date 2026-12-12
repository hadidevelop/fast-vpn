package com.fastvpn.app

import org.json.JSONArray
import org.json.JSONObject

// The settings of the stream modes, sent to the core with the TUN descriptor.
object ModeRequest {
    // Configs the core tests at most; the user's own go first.
    private const val XRAY_SENT = 60

    // The fragment variant the core takes ("a" or "b").
    fun variant(s: SettingsSnapshot): String = if (s.fragmentB) "b" else "a"

    // network is NetOperator.key: Auto tries first what worked there last.
    fun of(s: SettingsSnapshot, network: String = ""): JSONObject {
        val j = JSONObject()
        j.put(
            "tor",
            JSONObject().put("transport", s.torTransport.wire).put("bridges", s.torBridges).put("over_masque", s.torOverMasque),
        )
        val configs = (s.xrayConfigs.filter { !it.fromSub } + s.xrayConfigs.filter { it.fromSub }).take(XRAY_SENT)
        val xray = JSONObject().put("configs", JSONArray(configs.map { it.link })).put("pick", s.xrayPick)
        if (s.xrayFragment) xray.put("fragment", variant(s))
        j.put("xray", xray)
        j.put("direct", JSONObject().put("variant", variant(s)))
        s.autoMemory[network]?.let { j.put("auto_first", it) }
        j.put("psiphon", JSONObject().put("region", s.psiphonRegion))
        if (s.dnsttConfigured) {
            // The resolver tapped, else the best of the list; the other
            // working ones follow as fallbacks (and share the load when
            // parallel is on).
            val chosen = s.dnsttResolver.ifBlank {
                DnsTunnel.fallback(s.dnsResolvers, "", s.dnsTunnelTested).firstOrNull()
                    ?: s.dnsResolvers.firstOrNull()?.address ?: Config.DNSTT_RESOLVER
            }
            j.put(
                "dnstt",
                JSONObject().put("domain", s.dnsttDomain).put("pubkey", s.dnsttPubKey)
                    .put("resolver", chosen)
                    .put("socks_user", s.dnsttSocksUser).put("socks_pass", s.dnsttSocksPass)
                    .put("resolvers", JSONArray(DnsTunnel.fallback(s.dnsResolvers, chosen, s.dnsTunnelTested)))
                    .put("parallel", s.dnsParallel),
            )
        }
        if (s.sshConfigured) {
            j.put(
                "ssh",
                JSONObject().put("host", s.sshHost).put("port", s.sshPort).put("user", s.sshUser)
                    .put("password", s.sshPass).put("private_key", s.sshKey).put("transport", s.sshTransport.wire)
                    .put("proxy_host", s.sshProxyHost).put("proxy_port", s.sshProxyPort).put("sni", s.sshSni)
                    .put("payload", s.sshPayload).put("host_key", s.sshHostKey),
            )
        }
        if (s.awgConfigured) j.put("awg", JSONObject().put("conf", s.awgConf))
        // A chain: its modes from the outermost to the innermost.
        if (s.chainActive) {
            val hops = s.chainHops.mapIndexed { i, m ->
                val hop = JSONObject().put("mode", m.wire)
                val own = if (m == ConnectionMode.XRAY) ChainRules.xrayFor(s.chainXray.getOrNull(i).orEmpty(), s.xrayConfigs) else ""
                if (own.isNotEmpty()) hop.put("xray", JSONObject().put("pick", own))
                hop
            }
            j.put("chain", JSONObject().put("hops", JSONArray(hops)))
        }
        return j
    }
}
