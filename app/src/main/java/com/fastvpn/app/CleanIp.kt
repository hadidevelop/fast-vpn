package com.fastvpn.app

// A Cloudflare address the phone's own network reaches (core cfscan):
// TCP connect plus TLS handshake in ms, and the Cloudflare data centre
// that answered (colo, e.g. "FRA"; empty when not known).
data class CleanIp(val ip: String, val port: Int, val ms: Long, val tcpMs: Long = 0, val tlsMs: Long = 0, val colo: String = "") {
    // address:port, IPv6 in brackets.
    val endpoint: String get() = (if (':' in ip) "[$ip]" else ip) + ":" + port
}

data class CfProgress(val done: Int = 0, val ok: Int = 0, val total: Int = 0)

sealed interface CfScanEvent {
    data class Start(val total: Int, val sni: String, val ports: List<Int>) : CfScanEvent
    data class Found(val ip: CleanIp) : CfScanEvent
    data class Progress(val progress: CfProgress) : CfScanEvent
    data class Done(val results: List<CleanIp>) : CfScanEvent
}

// A config a clean IP can carry (VLESS/VMess/Trojan over ws, grpc,
// httpupgrade or xhttp behind a CDN): the name its TLS and Host keep, and
// its port.
data class CdnTarget(val link: String, val name: String, val sni: String, val port: Int)

object CleanIps {
    // How many the screen keeps: more is not useful and costs memory.
    const val KEEP = 200

    // Adds one result to the list kept fastest first; the same
    // address:port is kept once (the newer figure).
    fun merge(list: List<CleanIp>, ip: CleanIp): List<CleanIp> {
        if (ip.ms <= 0) return list
        val rest = list.filterNot { it.ip == ip.ip && it.port == ip.port }
        val at = rest.indexOfFirst { it.ms > ip.ms }.let { if (it < 0) rest.size else it }
        if (at >= KEEP) return rest
        return (rest.subList(0, at) + ip + rest.subList(at, rest.size)).take(KEEP)
    }

    // The scan's size: quick (about a quarter of Cloudflare's /24
    // networks) or full (one address in each), per port.
    fun limit(full: Boolean, ports: Int): Int = (if (full) 6000 else 1500) * ports.coerceIn(1, 6)

    // The Cloudflare HTTPS ports; the config's own first.
    val PORTS = listOf(443, 2053, 2083, 2087, 2096, 8443)

    fun ports(configPort: Int, all: Boolean): List<Int> {
        val own = configPort.takeIf { it in PORTS } ?: 443
        return if (all) listOf(own) + PORTS.filter { it != own } else listOf(own)
    }
}
