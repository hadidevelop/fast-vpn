package com.fastvpn.app

import org.json.JSONArray
import org.json.JSONObject

// The settings of the stream modes, sent to the core with the TUN descriptor.
object ModeRequest {
    // Configs the core tests at most; the user's own go first.
    private const val XRAY_SENT = 60

    // autoFirst: Auto's steps that worked before on this network (AutoLearn).
    fun of(s: SettingsSnapshot, autoFirst: List<String> = emptyList()): JSONObject {
        val j = JSONObject()
        if (autoFirst.isNotEmpty()) j.put("auto_first", JSONArray(autoFirst))
        j.put(
            "tor",
            JSONObject().put("transport", s.torTransport.wire).put("bridges", s.torBridges).put("over_masque", s.torOverMasque),
        )
        var all = s.xrayConfigs.filter { !it.fromSub } + s.xrayConfigs.filter { it.fromSub }
        // Through an outer hop without UDP (Psiphon, Tor), configs that
        // need UDP cannot work: they are left out (unless that is all there is).
        val chain = s.activeChain
        if (chain != null && s.chainInner == ConnectionMode.XRAY && !ChainRules.carriesUdp(chain)) {
            val tcp = all.filter { !XrayUdp.usesUdp(it.link) }
            if (tcp.isNotEmpty()) all = tcp
        }
        val configs = all.take(XRAY_SENT)
        j.put("xray", JSONObject().put("configs", JSONArray(configs.map { it.link })).put("pick", s.xrayPick))
        j.put("psiphon", JSONObject().put("region", s.psiphonRegion))
        if (s.dnsttConfigured) {
            j.put(
                "dnstt",
                JSONObject().put("domain", s.dnsttDomain).put("pubkey", s.dnsttPubKey)
                    .put("resolver", s.dnsttResolver.ifBlank { Config.DNSTT_RESOLVER })
                    .put("socks_user", s.dnsttSocksUser).put("socks_pass", s.dnsttSocksPass),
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
        // A chain: the chosen mode through an outer hop (never Firefox).
        s.activeChain?.let { j.put("chain", JSONObject().put("outer", it.wire)) }
        return j
    }
}
