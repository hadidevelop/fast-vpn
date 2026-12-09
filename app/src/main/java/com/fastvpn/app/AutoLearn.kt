package com.fastvpn.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.TelephonyManager
import java.security.MessageDigest

// Auto mode that learns: for each network (a Wi-Fi, told apart by a hash
// of its name or, when Android does not give the name, of its gateway and
// DNS servers; or a mobile carrier by its MCC-MNC), the Auto steps that
// connected there, most recent first. The core tries them before the
// others (tunRequest.auto_first). Only hashes and step names are kept, on
// the phone only; Settings can clear them with the history.
object AutoLearn {
    private const val PREFS = "auto_learn"
    private const val MAX_STEPS = 4
    private const val MAX_NETWORKS = 30

    // Auto's step names in the core (core/mobile/vpn.go autoSteps). Firefox
    // is Auto's last resort outside these steps and is never learned.
    val knownSteps = setOf("masque", "warp", "xray", "psiphon", "tor-masque", "tor", "dnstt", "ssh")

    // The steps learned for the network the phone is on, best first.
    fun firstFor(context: Context): List<String> {
        val key = networkKey(context) ?: return emptyList()
        return decode(prefs(context).getString("n:$key", null))
    }

    // Remembers that step connected Auto on the current network.
    fun record(context: Context, step: String) {
        if (step !in knownSteps) return
        val key = networkKey(context) ?: return
        val p = prefs(context)
        val list = mru(decode(p.getString("n:$key", null)), step)
        val order = lru(p.getString("order", "").orEmpty().split(',').filter { it.isNotEmpty() }, key)
        val e = p.edit().putString("n:$key", list.joinToString(",")).putString("order", order.kept.joinToString(","))
        order.dropped.forEach { e.remove("n:$it") }
        e.apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    // How many networks have something learned.
    fun count(context: Context): Int =
        prefs(context).getString("order", "").orEmpty().split(',').count { it.isNotEmpty() }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun decode(s: String?): List<String> =
        s.orEmpty().split(',').filter { it in knownSteps }.distinct().take(MAX_STEPS)

    // step first, then the others as they were, at most MAX_STEPS.
    internal fun mru(list: List<String>, step: String): List<String> =
        (listOf(step) + list.filter { it != step }).take(MAX_STEPS)

    internal class Lru(val kept: List<String>, val dropped: List<String>)

    // key moved to the front of the networks; the oldest beyond
    // MAX_NETWORKS are dropped.
    internal fun lru(order: List<String>, key: String): Lru {
        val all = listOf(key) + order.filter { it != key }
        return Lru(all.take(MAX_NETWORKS), all.drop(MAX_NETWORKS))
    }

    // A network's key: "wifi:<hash>", "cell:<mcc-mnc>", or null when there
    // is nothing to tell it apart by.
    internal fun keyOf(wifi: Boolean, ssid: String?, fingerprint: String, operator: String?): String? {
        if (wifi) {
            val name = ssid?.trim()?.removeSurrounding("\"").orEmpty()
            val basis = when {
                name.isNotEmpty() && name != "<unknown ssid>" -> "ssid:$name"
                fingerprint.isNotEmpty() -> "net:$fingerprint"
                else -> return null
            }
            return "wifi:" + hash(basis)
        }
        val op = operator?.filter { it.isDigit() }.orEmpty()
        return if (op.length in 5..6) "cell:$op" else null
    }

    internal fun hash(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(("fastvpn-learn|$s").toByteArray(Charsets.UTF_8))
        return d.take(8).joinToString("") { "%02x".format(it) }
    }

    // The underlying network (not the VPN) the phone is on now.
    private fun underlying(cm: ConnectivityManager): Network? {
        val active = cm.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        if (active != null && caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return active
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { n ->
            val c = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
            !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }

    fun networkKey(context: Context): String? = runCatching {
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return null
        val net = underlying(cm) ?: return null
        val caps = cm.getNetworkCapabilities(net) ?: return null
        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (wifi) {
            // Android gives the Wi-Fi's name only with location access,
            // which the app does not ask for; then the gateway and DNS
            // servers the network handed out tell it apart.
            val ssid = if (Build.VERSION.SDK_INT >= 29) {
                (caps.transportInfo as? WifiInfo)?.ssid
            } else {
                @Suppress("DEPRECATION")
                app.getSystemService(WifiManager::class.java)?.connectionInfo?.ssid
            }
            val lp = cm.getLinkProperties(net)
            val gw = lp?.routes?.filter { it.isDefaultRoute }?.mapNotNull { it.gateway?.hostAddress }.orEmpty().sorted()
            val dns = lp?.dnsServers?.mapNotNull { it.hostAddress }.orEmpty().sorted()
            val fp = (gw + dns + listOfNotNull(lp?.domains)).joinToString("|")
            keyOf(true, ssid, fp, null)
        } else {
            val tm = app.getSystemService(TelephonyManager::class.java)
            keyOf(false, null, "", tm?.networkOperator)
        }
    }.getOrNull()
}
