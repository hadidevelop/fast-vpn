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
    fun key(link: String): String {
        val l = link.trim()
        if (l.startsWith("{") || !l.contains("://")) return l
        return l.substringBefore('#')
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
