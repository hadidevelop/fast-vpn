package com.fastvpn.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.telephony.TelephonyManager
import androidx.core.content.edit

data class NetId(
    val key: String,
    val label: String,
    val type: Type,
) {
    enum class Type { CELLULAR, WIFI, ETHERNET, OTHER, NONE }
}

object NetInfo {
    private val IRAN_OPERATORS = mapOf(
        "43211" to "همراه اول",
        "43235" to "ایرانسل",
        "43220" to "رایتل",
        "43232" to "تالیا",
    )

    fun current(context: Context): NetId {
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.let { underlyingCaps(it) }
        val type = when {
            caps == null -> NetId.Type.NONE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetId.Type.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetId.Type.CELLULAR
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetId.Type.ETHERNET
            else -> NetId.Type.OTHER
        }
        return when (type) {
            NetId.Type.WIFI -> NetId("wifi", "Wi-Fi", type)
            NetId.Type.ETHERNET -> NetId("eth", "Ethernet", type)
            NetId.Type.CELLULAR -> {
                val tm = app.getSystemService(TelephonyManager::class.java)
                val code = safe { tm?.simOperator }.orEmpty().ifBlank { safe { tm?.networkOperator }.orEmpty() }
                val name = IRAN_OPERATORS[code]
                    ?: safe { tm?.networkOperatorName }.orEmpty().ifBlank { safe { tm?.simOperatorName }.orEmpty() }
                NetId(if (code.isNotBlank()) "cell:$code" else "cell", name.ifBlank { code.ifBlank { "Mobile" } }, type)
            }
            NetId.Type.NONE -> NetId("none", "", type)
            NetId.Type.OTHER -> NetId("other", "", type)
        }
    }

    private fun underlyingCaps(cm: ConnectivityManager): NetworkCapabilities? {
        val active: Network? = safe { cm.activeNetwork }
        val activeCaps = active?.let { safe { cm.getNetworkCapabilities(it) } }
        if (activeCaps != null && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return activeCaps

        @Suppress("DEPRECATION")
        val all = safe { cm.allNetworks }.orEmpty()
        return all.mapNotNull { safe { cm.getNetworkCapabilities(it) } }
            .filter { !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
            .sortedByDescending { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
            .firstOrNull()
    }

    private inline fun <T> safe(block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        null
    }
}

object ServerMemory {
    private const val PREFS = "servers"
    private const val KEY_MANUAL = "manual_server"
    private const val PREFIX_BEST = "best:"
    private const val PREFIX_PING = "best_ping:"

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun bestFor(c: Context, netKey: String): String? = prefs(c).getString(PREFIX_BEST + netKey, null)

    fun remember(c: Context, netKey: String, serverKey: String, ping: Long) {
        if (netKey == "none") return
        prefs(c).edit {
            putString(PREFIX_BEST + netKey, serverKey)
            putLong(PREFIX_PING + netKey, ping)
        }
    }

    fun forget(c: Context, netKey: String, serverKey: String) {
        val p = prefs(c)
        if (p.getString(PREFIX_BEST + netKey, null) == serverKey) {
            p.edit {
                remove(PREFIX_BEST + netKey)
                remove(PREFIX_PING + netKey)
            }
        }
    }

    fun manual(c: Context): String = prefs(c).getString(KEY_MANUAL, "").orEmpty()

    fun setManual(c: Context, serverKey: String) = prefs(c).edit { putString(KEY_MANUAL, serverKey) }
}
