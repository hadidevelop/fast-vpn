package com.fastvpn.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.telephony.TelephonyManager

// The network the phone is on, as far as the app can tell without a
// permission: Wi-Fi, or the mobile operator by its MCC+MNC. What works
// differs sharply between Iranian operators (MCI and Irancell run
// different firewalls), so Auto remembers what connected per network and
// a failure names the operator.
object NetOperator {
    // Iranian operators by MCC+MNC (432 is Iran).
    private val IRAN = mapOf(
        "43211" to Operators.Iran.MCI,
        "43235" to Operators.Iran.IRANCELL,
        "43220" to Operators.Iran.RIGHTEL,
        "43270" to Operators.Iran.TCI,
    )

    // A short key for the network: "wifi", "mobile:43235", or "" unknown.
    fun key(context: Context): String {
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true || caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) {
            return "wifi"
        }
        val plmn = plmn(app)
        return if (plmn.isNotEmpty()) "mobile:$plmn" else ""
    }

    // The operator's MCC+MNC: the network's, else the SIM's.
    private fun plmn(context: Context): String {
        val tm = context.getSystemService(TelephonyManager::class.java) ?: return ""
        val net = runCatching { tm.networkOperator }.getOrNull().orEmpty()
        if (net.length in 5..6 && net.all { it.isDigit() }) return net
        val sim = runCatching { tm.simOperator }.getOrNull().orEmpty()
        return if (sim.length in 5..6 && sim.all { it.isDigit() }) sim else ""
    }

    // The network as the user reads it: the Iranian operator's name, the
    // carrier's own name, or "Wi-Fi".
    fun name(context: Context, key: String): String {
        if (key == "wifi") return context.getString(R.string.net_wifi)
        val plmn = key.removePrefix("mobile:")
        IRAN[plmn]?.let { return context.getString(it.res) }
        val tm = context.getSystemService(TelephonyManager::class.java)
        val carrier = runCatching { tm?.networkOperatorName }.getOrNull().orEmpty().trim()
        return carrier.ifEmpty { context.getString(R.string.net_this) }
    }
}
