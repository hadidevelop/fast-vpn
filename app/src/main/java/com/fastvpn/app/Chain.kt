package com.fastvpn.app

// Which modes can be combined: an inner stream mode carried through an
// outer one. The same table is in the core (core/mobile/chain.go). Firefox
// mode is in neither slot, and nothing here offers it.
object ChainRules {
    val inners = listOf(ConnectionMode.XRAY, ConnectionMode.PSIPHON, ConnectionMode.TOR)

    fun outers(inner: ConnectionMode): List<ChainOuter> = when (inner) {
        ConnectionMode.XRAY -> listOf(ChainOuter.MASQUE, ChainOuter.WARP, ChainOuter.PSIPHON, ChainOuter.TOR)
        ConnectionMode.PSIPHON -> listOf(ChainOuter.MASQUE, ChainOuter.WARP, ChainOuter.TOR)
        ConnectionMode.TOR -> listOf(ChainOuter.MASQUE, ChainOuter.WARP)
        else -> emptyList()
    }

    fun ok(inner: ConnectionMode, outer: ChainOuter): Boolean = outer in outers(inner)

    // Whether the outer hop carries UDP for the inner mode (core: chainUDP).
    // MASQUE and WARP are IP tunnels; Psiphon and Tor carry TCP streams only.
    fun carriesUdp(outer: ChainOuter): Boolean = outer == ChainOuter.MASQUE || outer == ChainOuter.WARP
}

// Xray configs whose transport to the server is UDP (mKCP, QUIC, XHTTP over
// HTTP/3, and UDP-only protocols): they cannot go through an outer hop
// without UDP (Psiphon, Tor).
object XrayUdp {
    private val udpSchemes = setOf("hysteria", "hysteria2", "hy2", "tuic", "wireguard", "wg")
    private val udpNets = setOf("kcp", "mkcp", "quic")

    fun usesUdp(link: String): Boolean {
        val l = link.trim()
        if (l.startsWith("{")) return jsonUsesUdp(l)
        val scheme = l.substringBefore("://", "").lowercase()
        if (scheme.isEmpty()) return false
        if (scheme in udpSchemes) return true
        val rest = l.substringAfter("://").substringBefore('#')
        if (scheme == "vmess" && '?' !in rest) {
            val json = b64(rest) ?: return false
            return jsonFields(json)
        }
        val query = rest.substringAfter('?', "")
        val params = query.split('&').mapNotNull {
            val k = it.substringBefore('=').lowercase()
            if (k.isEmpty()) null else k to pct(it.substringAfter('=', "")).lowercase()
        }.toMap()
        val net = params["type"] ?: params["network"] ?: params["net"] ?: ""
        if (net in udpNets) return true
        if (net == "xhttp" || net == "splithttp") return params["alpn"].orEmpty().split(',').any { it.trim() == "h3" }
        return false
    }

    // vmess JSON: "net" and "alpn".
    private fun jsonFields(j: String): Boolean {
        val net = Regex("\"net\"\\s*:\\s*\"([^\"]*)\"").find(j)?.groupValues?.get(1)?.lowercase().orEmpty()
        if (net in udpNets) return true
        if (net == "xhttp" || net == "splithttp") {
            val alpn = Regex("\"alpn\"\\s*:\\s*\"([^\"]*)\"").find(j)?.groupValues?.get(1)?.lowercase().orEmpty()
            return alpn.split(',').any { it.trim() == "h3" }
        }
        return false
    }

    // An outbound JSON: streamSettings.network, and h3 in its alpn for XHTTP.
    private fun jsonUsesUdp(j: String): Boolean {
        val proto = Regex("\"protocol\"\\s*:\\s*\"([^\"]*)\"").find(j)?.groupValues?.get(1)?.lowercase().orEmpty()
        if (proto in udpSchemes) return true
        val net = Regex("\"network\"\\s*:\\s*\"([^\"]*)\"").find(j)?.groupValues?.get(1)?.lowercase().orEmpty()
        if (net in udpNets) return true
        if (net == "xhttp" || net == "splithttp") return Regex("\"h3\"").containsMatchIn(j)
        return false
    }

    private fun pct(s: String): String = runCatching { java.net.URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    // Base64 (standard or URL alphabet, padding optional), without
    // java.util.Base64 (API 26) or android.util (not in unit tests).
    internal fun b64(text: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val out = java.io.ByteArrayOutputStream()
        var buf = 0
        var bits = 0
        for (ch in text.trim()) {
            val c = when (ch) { '-' -> '+'; '_' -> '/'; else -> ch }
            if (c == '=') break
            if (c.isWhitespace()) continue
            val v = alphabet.indexOf(c)
            if (v < 0) return null
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buf shr bits) and 0xff)
            }
        }
        return runCatching { String(out.toByteArray(), Charsets.UTF_8) }.getOrNull()
    }
}

// Two configs are the same when their links differ only in the name after #.
object XrayDedup {
    // The same server from two lists often differs only in its name (the
    // #fragment), the case of the host or scheme, the order of the query
    // parameters or an empty one: all of these are left out of the key.
    // vmess:// (base64 JSON) is compared as written, without its name.
    fun key(link: String): String {
        val l = link.trim()
        if (l.startsWith("{") || !l.contains("://")) return l
        val noName = l.substringBefore('#')
        val scheme = noName.substringBefore("://").lowercase()
        val rest = noName.substringAfter("://")
        if (scheme == "vmess") return "$scheme://$rest"
        val beforeQuery = rest.substringBefore('?')
        val query = if ('?' in rest) rest.substringAfter('?') else ""
        val at = beforeQuery.lastIndexOf('@', startIndex = beforeQuery.indexOf('/').let { if (it < 0) beforeQuery.length else it } - 1)
        val user = if (at >= 0) beforeQuery.substring(0, at + 1) else ""
        val hostPath = beforeQuery.substring(at + 1)
        val host = hostPath.substringBefore('/').lowercase()
        val path = hostPath.substringAfter('/', "").trimEnd('/')
        val params = query.split('&').filter { it.isNotEmpty() && !it.endsWith('=') }.sorted()
        return buildString {
            append(scheme).append("://").append(user).append(host)
            if (path.isNotEmpty()) append('/').append(path)
            if (params.isNotEmpty()) append('?').append(params.joinToString("&"))
        }
    }

    // Keeps the first of each config, at most max.
    fun merge(lists: List<List<XrayConfig>>, max: Int): List<XrayConfig> {
        val seen = HashSet<String>()
        val out = ArrayList<XrayConfig>()
        for (l in lists) for (c in l) {
            if (out.size >= max) return out
            if (seen.add(key(c.link))) out += c
        }
        return out
    }
}

// A subscription address the app accepts: HTTPS with a host, nothing else.
object SubUrl {
    fun valid(url: String): Boolean {
        val u = url.trim()
        if (!u.startsWith("https://", ignoreCase = true) || u.length > 2048) return false
        if (u.any { it.isWhitespace() || it.code < 0x20 }) return false
        val host = u.substring(8).substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@').substringBefore(':')
        return host.isNotEmpty() && host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '[' || it == ']' }
    }
}
