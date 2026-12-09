package com.fastvpn.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import javax.net.ssl.HttpsURLConnection

// The leak test in Settings, while the VPN is connected. Each of IPv4, IPv6
// and DNS is looked at from both sides:
//  - through the VPN, by the core (EngineCore.leak): the address Cloudflare
//    sees over IPv4 and over IPv6, and the resolver Akamai sees for a query
//    sent to the VPN's DNS server;
//  - outside it, by the app itself (it is left out of its own VPN): the
//    same questions over the phone's own network;
//  - and the VPN's own setup: whether it takes all IPv6 in (::/0).
// The same address or resolver on both sides is a leak. Only Cloudflare
// (1.1.1.1) and Akamai (whoami.akamai.net) are asked; nothing is kept.
object LeakTest {
    enum class Verdict { OK, LEAK, UNKNOWN }

    data class Side(val ip: String = "", val country: String = "")

    data class Report(
        val v4: Verdict,
        val v4Vpn: Side,
        val v4Direct: Side,
        val v6: Verdict,
        val v6Vpn: Side,
        val v6Direct: Side,
        // The VPN takes all IPv6 in; null when Android did not say.
        val v6Routed: Boolean?,
        val dns: Verdict,
        val dnsVpn: List<String>,
        val dnsDirect: List<String>,
    )

    private const val V4_URL = "https://1.1.1.1/cdn-cgi/trace"
    private const val V6_URL = "https://[2606:4700:4700::1111]/cdn-cgi/trace"
    private const val WHOAMI = "whoami.akamai.net"
    private const val SIDE_MS = 10_000L

    suspend fun run(context: Context): Report = coroutineScope {
        val app = context.applicationContext
        val vpn = async { EngineCore.leak() }
        val d4 = async(Dispatchers.IO) { withTimeoutOrNull(SIDE_MS) { trace(V4_URL) } }
        val d6 = async(Dispatchers.IO) { withTimeoutOrNull(SIDE_MS) { trace(V6_URL) } }
        val dDns = async(Dispatchers.IO) { withTimeoutOrNull(SIDE_MS) { directResolvers() }.orEmpty() }
        val routed = withContext(Dispatchers.IO) { vpnRoutesAllV6(app) }
        val r = vpn.await()
        val v4Vpn = Side(r.ipv4.ip, r.ipv4.country)
        val v6Vpn = Side(r.ipv6.ip, r.ipv6.country)
        val v4Direct = d4.await() ?: Side()
        val v6Direct = d6.await() ?: Side()
        val dnsDirect = dDns.await()
        Report(
            v4 = judgeV4(v4Vpn, v4Direct),
            v4Vpn = v4Vpn, v4Direct = v4Direct,
            v6 = judgeV6(v6Vpn, v6Direct, routed),
            v6Vpn = v6Vpn, v6Direct = v6Direct, v6Routed = routed,
            dns = judgeDns(r.dnsResolvers, dnsDirect),
            dnsVpn = r.dnsResolvers, dnsDirect = dnsDirect,
        )
    }

    // IPv4: the address through the VPN must not be the phone's own, nor
    // in Iran.
    fun judgeV4(vpn: Side, direct: Side): Verdict = when {
        vpn.ip.isEmpty() -> Verdict.UNKNOWN
        direct.ip.isNotEmpty() && same(vpn.ip, direct.ip) -> Verdict.LEAK
        vpn.country.equals("IR", ignoreCase = true) -> Verdict.LEAK
        else -> Verdict.OK
    }

    // IPv6: no IPv6 through the VPN is fine while the VPN takes it all in
    // (the core drops it); the phone's own IPv6 through the VPN, or IPv6
    // left outside the VPN on a network that has it, is a leak.
    fun judgeV6(vpn: Side, direct: Side, routed: Boolean?): Verdict = when {
        vpn.ip.isNotEmpty() && direct.ip.isNotEmpty() && same(vpn.ip, direct.ip) -> Verdict.LEAK
        routed == false && direct.ip.isNotEmpty() -> Verdict.LEAK
        vpn.ip.isNotEmpty() && vpn.country.equals("IR", ignoreCase = true) -> Verdict.LEAK
        vpn.ip.isNotEmpty() -> Verdict.OK
        routed == true -> Verdict.OK
        direct.ip.isEmpty() && routed == null -> Verdict.UNKNOWN
        else -> Verdict.OK
    }

    // DNS: the resolver behind the VPN's DNS must not be the one the
    // phone's own network uses.
    fun judgeDns(vpn: List<String>, direct: List<String>): Verdict = when {
        vpn.isEmpty() -> Verdict.UNKNOWN
        vpn.any { v -> direct.any { same(it, v) } } -> Verdict.LEAK
        else -> Verdict.OK
    }

    private fun same(a: String, b: String): Boolean =
        a.trim().removePrefix("::ffff:").equals(b.trim().removePrefix("::ffff:"), ignoreCase = true)

    // Cloudflare's trace over the phone's own network.
    private fun trace(url: String): Side? {
        val c = runCatching { URL(url).openConnection() as HttpsURLConnection }.getOrNull() ?: return null
        return try {
            c.connectTimeout = 6_000
            c.readTimeout = 6_000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "curl/8.5.0")
            if (c.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = c.inputStream.use { it.readBytes().take(16 * 1024).toByteArray().decodeToString() }
            ExitParse.trace(body)?.let { Side(it.ip, it.country) }
        } catch (e: Exception) {
            null
        } finally {
            c.disconnect()
        }
    }

    // The resolver of the phone's own network, as Akamai sees it.
    private fun directResolvers(): List<String> = runCatching {
        InetAddress.getAllByName(WHOAMI).filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    // Whether the running VPN has a default IPv6 route (::/0).
    @Suppress("DEPRECATION")
    private fun vpnRoutesAllV6(context: Context): Boolean? = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val vpn = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
            ?: return@runCatching null
        val lp = cm.getLinkProperties(vpn) ?: return@runCatching null
        lp.routes.any { r ->
            val d = r.destination
            d.prefixLength == 0 && d.address is java.net.Inet6Address
        }
    }.getOrNull()
}
