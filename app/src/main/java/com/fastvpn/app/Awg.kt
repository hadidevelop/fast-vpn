package com.fastvpn.app

// An AmneziaWG .conf as far as the app needs it: enough to tell a usable
// config from a wrong paste and to show its server. The core reads it
// fully (core/internal/awg).
data class AwgConf(val endpoint: String, val obfuscated: Boolean) {
    companion object {
        private val keyRe = Regex("^[A-Za-z0-9+/]{43}=$")

        fun parse(text: String): AwgConf? {
            var section = ""
            var peers = 0
            val iface = HashMap<String, String>()
            val peer = HashMap<String, String>()
            for (raw in text.lines()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.substring(1, line.length - 1).trim().lowercase()
                    if (section == "peer") peers++
                    continue
                }
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                val k = line.substring(0, eq).trim().lowercase()
                val v = line.substring(eq + 1).trim()
                when {
                    section == "interface" -> iface[k] = v
                    section == "peer" && peers == 1 -> peer[k] = v
                }
            }
            val priv = iface["privatekey"] ?: return null
            val pub = peer["publickey"] ?: return null
            val endpoint = peer["endpoint"] ?: return null
            if (!keyRe.matches(priv) || !keyRe.matches(pub)) return null
            if (iface["address"].isNullOrBlank()) return null
            val port = endpoint.substringAfterLast(':', "").toIntOrNull() ?: return null
            if (port !in 1..65535 || endpoint.substringBeforeLast(':').isBlank()) return null
            val jmin = iface["jmin"]?.toIntOrNull() ?: 0
            val jmax = iface["jmax"]?.toIntOrNull() ?: 0
            if (jmin > jmax) return null
            val obf = listOf("jc", "s1", "s2", "h1", "i1").any { (iface[it] ?: "0") != "0" }
            return AwgConf(endpoint, obf)
        }
    }
}
