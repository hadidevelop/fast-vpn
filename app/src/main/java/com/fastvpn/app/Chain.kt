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
