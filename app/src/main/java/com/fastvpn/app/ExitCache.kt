package com.fastvpn.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

// The last address found for each connection (the mode and the server or
// config it went through, or the phone's own address with the VPN off),
// with the service that named it. Home shows it the moment that connection
// is back, marked as the last one, while the address is asked again.
// Kept on the phone only; cleared with the address check turned off.
object ExitCache {
    private const val PREFS = "exit_cache"
    private const val MAX = 40

    data class Entry(
        val ip: String,
        val country: String,
        val city: String,
        // The service that named the address (a host name).
        val source: String,
        val at: Long,
        val org: String = "",
        val asn: Int = 0,
    )

    private var prefs: SharedPreferences? = null

    private fun prefs(context: Context): SharedPreferences =
        prefs ?: context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).also { prefs = it }

    // A connection's name in the cache.
    fun key(direct: Boolean, mode: ConnectionMode, server: String): String =
        if (direct) "direct" else mode.wire + "|" + server.trim()

    private fun modeOf(key: String) = key.substringBefore('|')

    fun get(context: Context, key: String): Entry? =
        prefs(context).getString(key, null)?.let(::decode)

    // The entry of key, else the newest of the same mode (the server's
    // name is not known yet right after connecting).
    fun find(context: Context, key: String): Entry? {
        get(context, key)?.let { return it }
        if (key == "direct") return null
        val mode = modeOf(key)
        return prefs(context).all.entries
            .filter { it.key != "direct" && modeOf(it.key) == mode }
            .mapNotNull { (it.value as? String)?.let(::decode) }
            .maxByOrNull { it.at }
    }

    fun put(context: Context, key: String, e: Entry) {
        val p = prefs(context)
        val ed = p.edit().putString(key, encode(e))
        // Only the newest few connections are kept.
        val all = p.all
        if (all.size >= MAX && !all.containsKey(key)) {
            all.entries.mapNotNull { en -> (en.value as? String)?.let(::decode)?.let { en.key to it.at } }
                .sortedBy { it.second }
                .take(all.size - MAX + 1)
                .forEach { ed.remove(it.first) }
        }
        ed.apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    internal fun encode(e: Entry): String = JSONObject()
        .put("ip", e.ip).put("country", e.country).put("city", e.city).put("source", e.source).put("at", e.at).put("org", e.org).put("asn", e.asn)
        .toString()

    internal fun decode(s: String): Entry? = runCatching {
        val j = JSONObject(s)
        Entry(j.getString("ip"), j.optString("country"), j.optString("city"), j.optString("source"), j.optLong("at"), j.optString("org"), j.optInt("asn"))
    }.getOrNull()?.takeIf { it.ip.isNotEmpty() }

    // The service's name as the user reads it.
    fun providerName(source: String): String {
        val h = source.lowercase().removePrefix("www.")
        return when {
            h.isEmpty() -> ""
            h == "1.1.1.1" || h == "2606:4700:4700::1111" || h.endsWith("cloudflare.com") -> "Cloudflare"
            h.endsWith("ip.sb") -> "IP.SB"
            h.endsWith("ipinfo.io") -> "ipinfo.io"
            h.endsWith("ipwho.is") -> "ipwho.is"
            h.endsWith("geojs.io") -> "GeoJS"
            else -> h
        }
    }
}
