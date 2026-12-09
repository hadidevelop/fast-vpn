package com.fastvpn.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.net.Inet4Address
import java.net.NetworkInterface

object NetUtil {
    // Interfaces of the phone's Wi-Fi and its hotspot; never mobile data,
    // USB, or the VPN itself.
    private val sharePrefixes = listOf("wlan", "swlan", "ap", "softap", "wifi")

    fun shareAddresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { nif -> nif.isUp && !nif.isLoopback && sharePrefixes.any { nif.name.startsWith(it) } }
            .flatMap { nif -> nif.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }
            .map { it.hostAddress.orEmpty() }
            .filter { it.isNotEmpty() }
            .distinct()
    } catch (e: Exception) {
        emptyList()
    }

    // Private DNS in strict mode (a hostname): Android then sends DNS over TLS
    // to it, which Mozilla's proxy does not carry.
    fun privateDnsStrict(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val net = cm.allNetworks.firstOrNull { n ->
                val caps = cm.getNetworkCapabilities(n)
                caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } ?: return false
            val lp = cm.getLinkProperties(net) ?: return false
            lp.isPrivateDnsActive && !lp.privateDnsServerName.isNullOrEmpty()
        } catch (e: Exception) {
            false
        }
    }

    // "127.0.0.1:port" or "[::1]:port" (the core's API address): nothing else.
    fun isLoopbackHostPort(address: String): Boolean {
        val host = address.substringBeforeLast(':', "").removeSurrounding("[", "]")
        val port = address.substringAfterLast(':', "").toIntOrNull() ?: return false
        return (host == "127.0.0.1" || host == "::1") && port in 1..65535
    }
}
