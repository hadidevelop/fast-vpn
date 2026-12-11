package com.fastvpn.app

// Connect with one IP: the user gives an address (typed, or from one of the
// scanners) and the app works out what it is. Cloudflare's MASQUE gateways
// and WARP's WireGuard endpoints need no server of the user's own; any
// other address is taken as a clean CDN address for the chosen Xray
// config (its address replaced, SNI and Host kept).
object IpConnect {
    enum class Kind { MASQUE, WARP, CDN, BAD }

    data class Target(val kind: Kind, val ip: String, val port: Int) {
        // address:port as the core takes it, IPv6 in brackets.
        val endpoint: String get() = (if (':' in ip) "[$ip]" else ip) + ":" + port
    }

    const val MASQUE_PORT = 443
    const val WARP_PORT = 2408

    private val v4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

    // Splits "ip", "ip:port", "[v6]:port" or a bare IPv6 address.
    fun split(text: String): Pair<String, Int>? {
        val t = text.trim().removePrefix("udp://").removePrefix("tcp://")
        if (t.isEmpty()) return null
        if (t.startsWith("[")) {
            val end = t.indexOf(']')
            if (end < 0) return null
            val host = t.substring(1, end)
            val rest = t.substring(end + 1)
            val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: return null else 0
            return host to port
        }
        if (t.count { it == ':' } == 1) {
            val port = t.substringAfter(':').toIntOrNull() ?: return null
            return t.substringBefore(':') to port
        }
        return t to 0
    }

    private fun octets(ip: String): List<Int>? {
        val m = v4.matchEntire(ip) ?: return null
        val o = m.groupValues.drop(1).map { it.toInt() }
        return if (o.all { it in 0..255 }) o else null
    }

    private fun isV6(ip: String): Boolean =
        ip.count { it == ':' } >= 2 && ip.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' }

    fun parse(text: String): Target {
        val (ip, port) = split(text) ?: return Target(Kind.BAD, "", 0)
        if (port !in 0..65535) return Target(Kind.BAD, ip, 0)
        val o = octets(ip)
        val kind = when {
            o != null && o[0] == 162 && o[1] == 159 && o[2] in 197..199 -> Kind.MASQUE
            o != null && o[0] == 162 && o[1] == 159 && o[2] in 192..195 -> Kind.WARP
            o != null && o[0] == 188 && o[1] == 114 && o[2] in 96..99 -> Kind.WARP
            o != null -> Kind.CDN
            isV6(ip) -> {
                val l = ip.lowercase()
                when {
                    l.startsWith("2606:4700:102:") || l.startsWith("2606:4700:103:") || l.startsWith("2606:4700:104:") -> Kind.MASQUE
                    l.startsWith("2606:4700:d0:") || l.startsWith("2606:4700:d1:") -> Kind.WARP
                    else -> Kind.CDN
                }
            }
            else -> Kind.BAD
        }
        val p = when {
            port > 0 -> port
            kind == Kind.MASQUE -> MASQUE_PORT
            kind == Kind.WARP -> WARP_PORT
            else -> 0
        }
        return Target(kind, ip, p)
    }
}
