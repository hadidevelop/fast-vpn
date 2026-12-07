package com.hark.vpn

import java.net.URLDecoder

/** A parsed vless:// share link. Only the transports this app can build are accepted. */
data class VlessServer(
    val name: String,
    val uuid: String,
    val address: String,
    val port: Int,
    /** "ws" or "tcp" */
    val network: String,
    /** always "tls" (see parse()) */
    val security: String,
    val sni: String,
    val host: String,
    val path: String,
    val fingerprint: String,
    val alpn: List<String>,
    val flow: String,
) {
    /** Used to drop duplicate links. */
    val key: String get() = "$uuid@$address:$port|$network|$security|$sni|$host|$path"
}

object VlessParser {

    /** Splits a decoded subscription body into vless servers, skipping anything unsupported. */
    fun parseAll(lines: List<String>): List<VlessServer> =
        lines.mapNotNull { parse(it) }.distinctBy { it.key }

    /**
     * Parses vless://uuid@host:port?type=ws&security=tls&sni=..&host=..&path=..&fp=..&alpn=..#name
     * Returns null for malformed links or unsupported options (REALITY, gRPC, xhttp, VLESS encryption...).
     */
    fun parse(link: String): VlessServer? {
        val s = link.trim()
        if (!s.startsWith("vless://", ignoreCase = true)) return null
        var rest = s.substring("vless://".length)

        var name = ""
        val hashIdx = rest.indexOf('#')
        if (hashIdx >= 0) {
            name = decode(rest.substring(hashIdx + 1))
            rest = rest.substring(0, hashIdx)
        }

        var query = ""
        val qIdx = rest.indexOf('?')
        if (qIdx >= 0) {
            query = rest.substring(qIdx + 1)
            rest = rest.substring(0, qIdx)
        }
        rest = rest.trimEnd('/')

        val at = rest.lastIndexOf('@')
        if (at <= 0) return null
        val uuid = decode(rest.substring(0, at)).trim()
        val hostPort = rest.substring(at + 1)

        val address: String
        val portStr: String
        if (hostPort.startsWith("[")) {
            val end = hostPort.indexOf(']')
            if (end < 0) return null
            address = hostPort.substring(1, end)
            portStr = hostPort.substring(end + 1).removePrefix(":")
        } else {
            val c = hostPort.lastIndexOf(':')
            if (c < 0) return null
            address = hostPort.substring(0, c)
            portStr = hostPort.substring(c + 1)
        }
        val port = portStr.toIntOrNull() ?: return null
        if (uuid.isEmpty() || address.isBlank() || port !in 1..65535) return null

        val p = HashMap<String, String>()
        if (query.isNotEmpty()) {
            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val k = if (eq >= 0) pair.substring(0, eq) else pair
                val v = if (eq >= 0) pair.substring(eq + 1) else ""
                p[decode(k).lowercase()] = decode(v)
            }
        }

        val encryption = p["encryption"].orEmpty()
        if (encryption.isNotEmpty() && encryption != "none") return null

        val network = when (p["type"].orEmpty().lowercase()) {
            "", "tcp", "raw" -> "tcp"
            "ws" -> "ws"
            else -> return null
        }
        if (network == "tcp" && p["headertype"].orEmpty().let { it.isNotEmpty() && it != "none" }) return null

        // Only TLS is accepted: this Xray version refuses plain VLESS to public addresses
        // ("vless without TLS or other encryption is prohibited"), and REALITY is not built here.
        val security = when (p["security"].orEmpty().lowercase()) {
            "tls" -> "tls"
            else -> return null
        }

        val hostParam = p["host"].orEmpty().trim()
        val sni = p["sni"].orEmpty().ifBlank { p["peer"].orEmpty() }.ifBlank { hostParam }.ifBlank { address }
        val path = p["path"].orEmpty().ifBlank { "/" }
        val fp = p["fp"].orEmpty().ifBlank { "chrome" }
        val alpn = p["alpn"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val flow = p["flow"].orEmpty().let {
            if (network == "tcp" && security == "tls" && (it == "xtls-rprx-vision" || it == "xtls-rprx-vision-udp443")) it else ""
        }

        return VlessServer(
            name = name.ifBlank { "$address:$port" },
            uuid = uuid,
            address = address,
            port = port,
            network = network,
            security = security,
            sni = sni,
            host = hostParam,
            path = if (path.startsWith("/")) path else "/$path",
            fingerprint = fp,
            alpn = alpn,
            flow = flow,
        )
    }

    /** Percent-decoding that keeps a literal '+' (paths and names may contain it). */
    private fun decode(s: String): String = try {
        URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (e: Exception) {
        s
    }
}
