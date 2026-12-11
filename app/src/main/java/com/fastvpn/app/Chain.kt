package com.fastvpn.app

// Mode chains: two or more modes in a row, the first one talking to the
// phone's network and each next one reaching its servers through the one
// before it. Any mode can be at any place, with the same few limits the
// core checks (core/mobile/chain.go): each mode once (Xray may come again,
// each Xray hop with its own config), Direct only first,
// WARP (WireGuard needs UDP) first or right after MASQUE, AmneziaWG first
// or right after MASQUE or WARP, dnstt after
// another mode only with a DoH or DoT resolver.
object ChainRules {
    const val MAX = 5

    // The modes a chain can use, in the order the builder offers them.
    val modes = listOf(
        ConnectionMode.MASQUE, ConnectionMode.WARP, ConnectionMode.XRAY, ConnectionMode.PSIPHON,
        ConnectionMode.TOR, ConnectionMode.DNSTT, ConnectionMode.SSH, ConnectionMode.AWG, ConnectionMode.DIRECT, ConnectionMode.FIREFOX,
    )

    fun dnsttChainable(resolver: String): Boolean {
        val r = resolver.trim()
        return r.startsWith("https://") || r.startsWith("tls://")
    }

    // Whether m can be added after hops.
    fun canAdd(hops: List<ConnectionMode>, m: ConnectionMode, dnsttResolver: String = ""): Boolean {
        if (m !in modes || hops.size >= MAX) return false
        if (m in hops && m != ConnectionMode.XRAY) return false
        val prev = hops.lastOrNull()
        return when (m) {
            ConnectionMode.DIRECT -> prev == null
            ConnectionMode.WARP -> prev == null || prev == ConnectionMode.MASQUE
            ConnectionMode.AWG -> prev == null || prev == ConnectionMode.MASQUE || prev == ConnectionMode.WARP
            ConnectionMode.DNSTT -> prev == null || dnsttChainable(dnsttResolver)
            else -> true
        }
    }

    // Whether the whole list can run as it is.
    fun valid(hops: List<ConnectionMode>, dnsttResolver: String = ""): Boolean {
        if (hops.size < 2 || hops.size > MAX) return false
        for (i in hops.indices) {
            if (!canAdd(hops.subList(0, i), hops[i], dnsttResolver)) return false
        }
        return true
    }

    fun parse(text: String): List<ConnectionMode> {
        val seen = HashSet<ConnectionMode>()
        return text.split(',').mapNotNull { n -> ConnectionMode.entries.firstOrNull { it.name == n.trim() } }
            .filter { it in modes && (seen.add(it) || it == ConnectionMode.XRAY) }
            .take(MAX)
    }

    // The Xray config of each hop ("" = the chosen config), as long as hops.
    fun alignXray(hops: List<ConnectionMode>, picks: List<String>): List<String> =
        hops.indices.map { i -> if (hops[i] == ConnectionMode.XRAY) picks.getOrNull(i).orEmpty() else "" }

    // The config link an Xray hop uses, or "" for the chosen one; a config
    // removed since then falls back to the chosen one too.
    fun xrayFor(pick: String, configs: List<XrayConfig>): String =
        if (pick.isNotBlank() && configs.any { it.link == pick }) pick else ""

    fun format(hops: List<ConnectionMode>): String = hops.joinToString(",") { it.name }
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
