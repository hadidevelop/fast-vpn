package com.fastvpn.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import com.fastvpn.app.ui.ExitCheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

// Reads the answers of the address sources: Cloudflare's trace (key=value
// lines) and the JSON ones (ip.sb, ipinfo.io, ipwho.is). Plain Kotlin, no
// Android classes, so the JVM tests cover it.
object ExitParse {
    fun trace(body: String): ExitInfo? {
        var ip = ""
        var loc = ""
        for (line in body.lineSequence()) {
            val i = line.indexOf('=')
            if (i <= 0) continue
            when (line.substring(0, i).trim()) {
                "ip" -> ip = line.substring(i + 1).trim()
                "loc" -> loc = line.substring(i + 1).trim()
            }
        }
        return checked(ip, loc, "")
    }

    fun json(body: String): ExitInfo? {
        if (Regex("\"success\"\\s*:\\s*false").containsMatchIn(body)) return null
        val ip = field(body, "ip")
        val code = field(body, "country_code").ifEmpty { field(body, "country").takeIf { it.length == 2 }.orEmpty() }
        var org = field(body, "asn_organization").ifEmpty { field(body, "organization_name") }
            .ifEmpty { field(body, "isp") }.ifEmpty { field(body, "organization") }.ifEmpty { field(body, "org") }
        var asn = Regex("\"asn\"\\s*:\\s*\"?(?:AS)?(\\d{1,10})").find(body)?.groupValues?.get(1)?.toLongOrNull()?.toInt() ?: 0
        // ipinfo.io: "org": "AS44244 Iran Cell ..."
        Regex("^AS(\\d{1,10})\\s+(.+)$", RegexOption.IGNORE_CASE).find(org.trim())?.let {
            if (asn == 0) asn = it.groupValues[1].toLongOrNull()?.toInt() ?: 0
            org = it.groupValues[2]
        }
        return checked(ip, code, field(body, "city"))?.copy(org = cleanOrg(org), asn = maxOf(asn, 0))
    }

    // A network name of printable text without markup, at most 80
    // characters; else "".
    fun cleanOrg(s: String): String {
        val t = s.trim().replace(Regex("\\s+"), " ")
        if (t.isEmpty() || t.length > 80) return ""
        return if (t.all { !it.isISOControl() && it !in "<>{}\\`\"" }) t else ""
    }

    fun parse(url: String, body: String): ExitInfo? =
        if (url.endsWith("/cdn-cgi/trace")) trace(body) else json(body)

    private fun checked(ip: String, country: String, city: String): ExitInfo? {
        val addr = ip.trim().removePrefix("::ffff:")
        if (!ExitCheck.validIp(addr) || !public(addr)) return null
        val c = ExitCheck.country(country).takeIf { it != "XX" && it != "T1" }.orEmpty()
        return ExitInfo(addr, c, ExitCheck.city(city))
    }

    // Not a private, carrier-NAT, loopback, link-local or the VPN's own
    // address (Config.VPN_ADDRESS is in 172.16/12).
    private fun public(ip: String): Boolean {
        if (':' in ip) {
            val l = ip.lowercase()
            return !(l == "::1" || l.startsWith("fe8") || l.startsWith("fe9") || l.startsWith("fea") || l.startsWith("feb") ||
                l.startsWith("fc") || l.startsWith("fd") || l.startsWith("::"))
        }
        val p = ip.split('.').map { it.toInt() }
        return when {
            p[0] == 0 || p[0] == 10 || p[0] == 127 || p[0] >= 224 -> false
            p[0] == 100 && p[1] in 64..127 -> false
            p[0] == 169 && p[1] == 254 -> false
            p[0] == 172 && p[1] in 16..31 -> false
            p[0] == 192 && p[1] == 168 -> false
            else -> true
        }
    }

    // A string field of a flat JSON object, unescaped; "" when missing.
    fun field(body: String, name: String): String {
        val m = Regex("\"" + Regex.escape(name) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(body) ?: return ""
        val raw = m.groupValues[1]
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch != '\\' || i + 1 >= raw.length) {
                out.append(ch)
                i++
                continue
            }
            when (val e = raw[i + 1]) {
                'u' -> {
                    val hex = raw.substring(i + 2, minOf(i + 6, raw.length))
                    val v = hex.toIntOrNull(16)
                    if (hex.length == 4 && v != null) out.append(v.toChar()) else return ""
                    i += 6
                    continue
                }
                'n' -> out.append('\n')
                't' -> out.append('\t')
                else -> out.append(e)
            }
            i += 2
        }
        return out.toString()
    }
}

// The address asked from the app's own process, apart from the core: with
// the VPN off, directly; with it on, over the VPN's Network when Android lets
// the app use it (the app is left out of its own VPN, so it usually does
// not, and the core's answer is the one that counts then).
object AppExitLookup {
    private const val TAG = "FastVpnExit"
    private val SOURCES = listOf(
        "https://1.1.1.1/cdn-cgi/trace",
        "https://api.ip.sb/geoip",
        "https://ipinfo.io/json",
        "https://www.cloudflare.com/cdn-cgi/trace",
    )
    private const val TOTAL_MS = 12_000L

    // cloudflareOnly: the privacy setting, only Cloudflare is asked.
    fun sources(cloudflareOnly: Boolean): List<String> =
        if (cloudflareOnly) SOURCES.filter { it.contains("1.1.1.1") || it.contains("cloudflare.com") } else SOURCES

    suspend fun lookup(context: Context, throughVpn: Boolean, cloudflareOnly: Boolean = false): ExitInfo? {
        val sources = sources(cloudflareOnly)
        val network: Network? = if (throughVpn) vpnNetwork(context) ?: run {
            log("no VPN network to bind to")
            return null
        } else {
            null
        }
        return withTimeoutOrNull(TOTAL_MS) {
            coroutineScope {
                val answers = Channel<ExitInfo?>(sources.size)
                val jobs = sources.mapIndexed { i, url ->
                    launch(Dispatchers.IO) {
                        kotlinx.coroutines.delay(i * 250L)
                        answers.send(ask(network, url))
                    }
                }
                var got: ExitInfo? = null
                for (k in sources.indices) {
                    val a = answers.receive() ?: continue
                    val g = got
                    got = when {
                        g == null -> a
                        a.ip == g.ip -> g.copy(
                            country = g.country.ifEmpty { a.country },
                            city = g.city.ifEmpty { a.city },
                            org = g.org.ifEmpty { a.org },
                            asn = if (g.org.isEmpty()) a.asn else g.asn,
                        )
                        else -> g
                    }
                    // Done once the network is named (Home shows it, not a city).
                    if (got?.org?.isNotEmpty() == true) break
                }
                jobs.forEach { it.cancel() }
                got
            }
        }
    }

    private fun vpnNetwork(context: Context): Network? = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    }.getOrNull()

    private fun ask(network: Network?, url: String): ExitInfo? {
        val u = try {
            URL(url)
        } catch (e: Exception) {
            return null
        }
        val c = try {
            (if (network != null) network.openConnection(u) else u.openConnection()) as HttpsURLConnection
        } catch (e: Exception) {
            log("$url: ${e.javaClass.simpleName} ${e.message}")
            return null
        }
        return try {
            c.connectTimeout = 5_000
            c.readTimeout = 6_000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "curl/8.5.0")
            c.setRequestProperty("Accept", "application/json, text/plain")
            val code = c.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                log("$url: HTTP $code")
                return null
            }
            val body = c.inputStream.use { input ->
                val buf = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(4096)
                while (buf.size() < 16 * 1024) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    buf.write(chunk, 0, n)
                }
                buf.toString("UTF-8")
            }
            ExitParse.parse(url, body)?.copy(source = u.host)
                .also { log("$url: ${if (it == null) "no address in the answer" else "ok"}") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("$url: ${e.javaClass.simpleName} ${e.message}")
            null
        } finally {
            c.disconnect()
        }
    }

    fun log(msg: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, msg)
    }
}
