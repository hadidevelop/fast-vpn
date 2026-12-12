package com.fastvpn.app

import java.net.URLDecoder
import java.net.URLEncoder

// A dnstt server: its zone, public key and the login of the SOCKS5 proxy
// behind it. The resolver is chosen apart (DnsResolver), so one server
// works through any resolver the scanner finds.
data class TunnelProfile(
    val id: String,
    val name: String,
    val domain: String,
    val pubkey: String,
    val user: String = "",
    val pass: String = "",
    // A resolver the link came with, offered once on import.
    val resolver: String = "",
)

// A resolver in the DNS list. ms: a plain query in ms (-1 no answer, 0 not
// measured); tunnel: whether a dnstt poll for the default server came back.
data class DnsResolver(
    val address: String,
    val ms: Long = 0,
    val tunnel: TunnelCheck = TunnelCheck.UNTESTED,
    val tunnelMs: Long = 0,
)

enum class TunnelCheck { OK, FAIL, UNTESTED }

data class DnsProgress(val done: Int = 0, val ok: Int = 0, val tunnel: Int = 0, val total: Int = 0)

sealed interface DnsScanEvent {
    data class Start(val total: Int, val tunnel: Boolean) : DnsScanEvent
    data class Found(val resolver: DnsResolver) : DnsScanEvent
    data class Progress(val progress: DnsProgress) : DnsScanEvent
    data class Done(val results: List<DnsResolver>) : DnsScanEvent
}

object DnsTunnel {
    // How many resolvers one connect may fall back over.
    const val FALLBACK = 5

    // How many the list keeps.
    const val KEEP = 300

    fun validDomain(d: String): Boolean =
        d.contains('.') && d.length <= 200 && d.none { it == ' ' || it == '/' || it == ':' || it == '@' } &&
            !d.startsWith('.') && d.split('.').all { it.isNotEmpty() && it.length <= 63 }

    fun validKey(k: String): Boolean = k.length == 64 && k.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }

    // A resolver as the core takes it: udp://ip:port, https://... or
    // tls://host:port; null when it is none of these.
    fun normalize(input: String): String? {
        val s = input.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("https://")) return s.takeIf { it.length > 8 && ' ' !in it }
        if (s.startsWith("tls://")) {
            val hp = s.removePrefix("tls://")
            if (hp.isEmpty() || ' ' in hp || '/' in hp) return null
            val hasPort = if (hp.startsWith("[")) hp.contains("]:") else hp.count { it == ':' } == 1
            return "tls://" + if (hasPort) hp else "$hp:853"
        }
        val hp = s.removePrefix("udp://")
        var host = hp
        var port = 53
        when {
            hp.startsWith("[") -> {
                val end = hp.indexOf(']')
                if (end < 0) return null
                host = hp.substring(1, end)
                val rest = hp.substring(end + 1)
                if (rest.isNotEmpty()) port = rest.removePrefix(":").toIntOrNull() ?: return null
            }
            hp.count { it == ':' } == 1 -> {
                host = hp.substringBefore(':')
                port = hp.substringAfter(':').toIntOrNull() ?: return null
            }
        }
        if (port !in 1..65535) return null
        return when {
            isIpv4(host) -> "udp://$host:$port"
            ':' in host && host.all { it.isLetterOrDigit() || it == ':' || it == '.' } -> "udp://[$host]:$port"
            else -> null
        }
    }

    fun isIpv4(s: String): Boolean {
        val p = s.split('.')
        return p.size == 4 && p.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) && it.toInt() <= 255 }
    }

    // Many resolvers pasted at once: any separator, each kept once.
    fun parseMany(text: String): List<String> =
        text.split(',', ' ', '\n', '\t', ';', '\r').mapNotNull { normalize(it) }.distinct()

    // What the list shows: the address without udp:// and :53.
    fun label(address: String): String {
        if (!address.startsWith("udp://")) return address
        val a = address.removePrefix("udp://")
        return if (a.endsWith(":53")) a.removeSuffix(":53").removePrefix("[").removeSuffix("]") else a
    }

    // Tunnel-capable first, then answering ones, each fastest first; silent
    // ones and the never measured last, in the order added.
    fun sorted(list: List<DnsResolver>): List<DnsResolver> = list.sortedWith(
        compareBy<DnsResolver>(
            {
                when {
                    it.tunnel == TunnelCheck.OK -> 0
                    it.ms > 0 && it.tunnel == TunnelCheck.UNTESTED -> 1
                    it.ms > 0 -> 2
                    it.ms == 0L -> 3
                    else -> 4
                }
            },
            { if (it.tunnel == TunnelCheck.OK && it.tunnelMs > 0) it.tunnelMs else if (it.ms > 0) it.ms else Long.MAX_VALUE },
        ),
    )

    // The resolvers a connect goes through: the chosen one first, then the
    // best others that work, at most FALLBACK in all.
    fun fallback(list: List<DnsResolver>, chosen: String, tunnelTested: Boolean): List<String> {
        val good = sorted(list).filter { r ->
            if (tunnelTested) r.tunnel == TunnelCheck.OK else r.ms > 0 && r.tunnel != TunnelCheck.FAIL
        }.map { it.address }
        return (listOfNotNull(chosen.takeIf { it.isNotBlank() }) + good).distinct().take(FALLBACK)
    }

    // Adds or updates entries, keeping figures already known for an
    // address when the new one has none.
    fun merge(list: List<DnsResolver>, add: List<DnsResolver>): List<DnsResolver> {
        val map = LinkedHashMap<String, DnsResolver>()
        list.forEach { map[it.address] = it }
        add.forEach { n ->
            val old = map[n.address]
            map[n.address] = if (old != null && n.ms == 0L && n.tunnel == TunnelCheck.UNTESTED) old else n
        }
        return map.values.toList().takeLast(KEEP)
    }

    fun isLink(line: String): Boolean {
        val l = line.trim().lowercase()
        return l.startsWith("dnstt://") || l.startsWith("slipnet://") || l.startsWith("dnst://")
    }

    // Reads the server links in text. Returns the profiles found and the
    // reason the first unusable link was refused ("" when none was).
    fun parseLinks(text: String): Pair<List<TunnelProfile>, String> {
        val out = ArrayList<TunnelProfile>()
        var why = ""
        text.split('\n', ' ', '\r', '\t').map { it.trim() }.filter { isLink(it) }.forEach { l ->
            val r = runCatching { parseLink(l) }.getOrElse { Result.failure(it) }
            r.onSuccess { out.add(it) }.onFailure { if (why.isEmpty()) why = it.message.orEmpty().ifEmpty { "bad link" } }
        }
        return out.distinctBy { it.domain.lowercase() + "|" + it.pubkey.lowercase() + "|" + it.user } to why
    }

    fun parseLink(link: String): Result<TunnelProfile> {
        val l = link.trim()
        val lower = l.lowercase()
        return when {
            lower.startsWith("dnstt://") -> parseDnstt(l)
            lower.startsWith("slipnet://") -> parseSlipnet(l)
            lower.startsWith("dnst://") -> parseDnst(l)
            else -> Result.failure(IllegalArgumentException("not a DNS tunnel link"))
        }
    }

    // dnstt://DOMAIN?pubkey=HEX&user=U&pass=P&resolver=R#name, also
    // dnstt://PUBKEY@DOMAIN and dnstt://USER:PASS@DOMAIN?pubkey=HEX.
    private fun parseDnstt(link: String): Result<TunnelProfile> {
        var rest = link.substring("dnstt://".length)
        val name = rest.substringAfter('#', "").let(::dec)
        rest = rest.substringBefore('#')
        val query = rest.substringAfter('?', "")
        rest = rest.substringBefore('?').trimEnd('/')
        val q = query.split('&').filter { '=' in it }.associate { it.substringBefore('=').lowercase() to dec(it.substringAfter('=')) }
        var key = q["pubkey"] ?: q["pk"] ?: q["key"] ?: ""
        var user = q["user"] ?: q["username"] ?: ""
        var pass = q["pass"] ?: q["password"] ?: ""
        var domain = rest
        if ('@' in rest) {
            val info = dec(rest.substringBeforeLast('@'))
            domain = rest.substringAfterLast('@')
            if (validKey(info)) {
                key = info
            } else if (':' in info) {
                user = info.substringBefore(':')
                pass = info.substringAfter(':')
            }
        }
        domain = q["domain"] ?: domain
        return make(name, domain, key, user, pass, q["resolver"] ?: q["dns"] ?: "")
    }

    // slipnet://BASE64 of fields joined by '|' (SlipNet and SlipGate):
    // 1 type, 2 name, 3 domain, 4 resolvers host:port:auth, 11 public key,
    // 12/13 SOCKS login, 21 DoH URL, 22 DNS transport.
    private fun parseSlipnet(link: String): Result<TunnelProfile> {
        val body = link.substring("slipnet://".length).substringBefore('#').trim()
        val f = String(base64(body) ?: return Result.failure(IllegalArgumentException("damaged slipnet link")), Charsets.UTF_8).split('|')
        val type = f.getOrNull(1).orEmpty()
        if (type != "dnstt") {
            return Result.failure(IllegalArgumentException("slipnet type $type"))
        }
        val first = f.getOrNull(4).orEmpty().split(',').firstOrNull().orEmpty()
        val parts = first.split(':')
        val host = if (parts.size >= 2) parts.dropLast(if (parts.size >= 3) 2 else 1).joinToString(":") else ""
        val port = if (parts.size >= 3) parts[parts.size - 2] else parts.getOrNull(1).orEmpty()
        var resolver = if (host.isNotEmpty()) normalize("$host:${port.ifEmpty { "53" }}").orEmpty() else ""
        when (f.getOrNull(22)) {
            "https" -> f.getOrNull(21)?.takeIf { it.startsWith("https://") }?.let { resolver = it }
            "tls" -> if (host.isNotEmpty()) resolver = normalize("tls://$host").orEmpty()
        }
        if (resolver == "udp://8.8.8.8:53") resolver = ""
        return make(f.getOrNull(2).orEmpty(), f.getOrNull(3).orEmpty(), f.getOrNull(11).orEmpty(), f.getOrNull(12).orEmpty(), f.getOrNull(13).orEmpty(), resolver)
    }

    // dnst://BASE64URL of JSON (dnstm): {tag, transport: {type, domain,
    // pubkey}, backend: {type, user, password}}.
    private fun parseDnst(link: String): Result<TunnelProfile> {
        val body = link.substring("dnst://".length).substringBefore('#').trim()
        val json = String(base64(body) ?: return Result.failure(IllegalArgumentException("damaged dnst link")), Charsets.UTF_8)
        val root = MiniJson.parse(json) as? Map<*, *> ?: return Result.failure(IllegalArgumentException("damaged dnst link"))
        val t = root["transport"] as? Map<*, *> ?: emptyMap<String, Any>()
        val b = root["backend"] as? Map<*, *> ?: emptyMap<String, Any>()
        if (t["type"] != "dnstt") return Result.failure(IllegalArgumentException("dnst type ${t["type"]}"))
        val backend = b["type"]?.toString().orEmpty()
        if (backend.isNotEmpty() && backend != "socks") return Result.failure(IllegalArgumentException("dnst backend $backend"))
        return make(root["tag"]?.toString().orEmpty(), t["domain"]?.toString().orEmpty(), t["pubkey"]?.toString().orEmpty(), b["user"]?.toString().orEmpty(), b["password"]?.toString().orEmpty(), "")
    }

    private fun make(name: String, domain: String, key: String, user: String, pass: String, resolver: String): Result<TunnelProfile> {
        val d = domain.trim().trimEnd('.').lowercase()
        val k = key.trim().lowercase()
        if (!validDomain(d)) return Result.failure(IllegalArgumentException("domain"))
        if (!validKey(k)) return Result.failure(IllegalArgumentException("public key"))
        val id = (d + k.take(8)).hashCode().toUInt().toString(16)
        return Result.success(TunnelProfile(id, name.trim().ifEmpty { d }, d, k, user, pass, normalize(resolver).orEmpty()))
    }

    // The link Fast VPN shares and its server script prints.
    fun link(p: TunnelProfile): String {
        val sb = StringBuilder("dnstt://").append(p.domain).append("?pubkey=").append(p.pubkey)
        if (p.user.isNotEmpty()) sb.append("&user=").append(enc(p.user))
        if (p.pass.isNotEmpty()) sb.append("&pass=").append(enc(p.pass))
        if (p.name.isNotEmpty() && p.name != p.domain) sb.append('#').append(enc(p.name))
        return sb.toString()
    }

    private fun dec(s: String) = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    // Standard or URL-safe base64, padded or not; null when damaged.
    fun base64(input: String): ByteArray? {
        val s = input.filterNot { it.isWhitespace() }.trimEnd('=')
        val out = java.io.ByteArrayOutputStream(s.length * 3 / 4)
        var buf = 0
        var bits = 0
        for (c in s) {
            val v = when (c) {
                in 'A'..'Z' -> c - 'A'
                in 'a'..'z' -> c - 'a' + 26
                in '0'..'9' -> c - '0' + 52
                '+', '-' -> 62
                '/', '_' -> 63
                else -> return null
            }
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buf shr bits) and 0xff)
            }
        }
        return out.toByteArray()
    }
}

// A small JSON reader for share links, so they parse the same in unit
// tests as on the phone: objects, arrays, strings, numbers, true, false, null.
internal object MiniJson {
    fun parse(text: String): Any? = runCatching { P(text).run { val v = value(); ws(); if (i != s.length) null else v } }.getOrNull()

    private class P(val s: String) {
        var i = 0

        fun ws() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun value(): Any? {
            ws()
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> num()
            }
        }

        fun word(w: String, v: Any?): Any? {
            require(s.startsWith(w, i))
            i += w.length
            return v
        }

        fun num(): Any {
            val st = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            require(i > st)
            return s.substring(st, i).toDouble()
        }

        fun str(): String {
            i++
            val sb = StringBuilder()
            while (true) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        when (val e = s[i++]) {
                            'n' -> sb.append('\n')
                            't' -> sb.append('\t')
                            'r' -> sb.append('\r')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'u' -> {
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun obj(): Map<String, Any?> {
            i++
            val m = LinkedHashMap<String, Any?>()
            ws()
            if (s[i] == '}') {
                i++
                return m
            }
            while (true) {
                ws()
                val k = str()
                ws()
                require(s[i++] == ':')
                m[k] = value()
                ws()
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return m
                    else -> throw IllegalArgumentException()
                }
            }
        }

        fun arr(): List<Any?> {
            i++
            val l = ArrayList<Any?>()
            ws()
            if (s[i] == ']') {
                i++
                return l
            }
            while (true) {
                l.add(value())
                ws()
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return l
                    else -> throw IllegalArgumentException()
                }
            }
        }
    }
}
