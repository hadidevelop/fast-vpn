package com.hark.vpn

import android.content.Context
import android.util.Base64
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Downloads the subscription, keeps the last good copy on disk, and falls back to it. */
object Subscription {
    private const val TAG = "HarkSub"
    private const val CACHE_FILE = "sub_cache.txt"
    private const val MAX_BYTES = 1 shl 20

    fun loadServers(context: Context): List<VlessServer> {
        val cache = File(context.filesDir, CACHE_FILE)

        val url = AppSettings.value.subUrl
        val fetched = if (url.isBlank()) null else try {
            download(url)
        } catch (e: Exception) {
            Log.w(TAG, "subscription download failed: ${e.message}")
            lastError = e.message ?: e.toString()
            null
        }
        if (fetched != null) lastError = ""

        var servers = fetched?.let { VlessParser.parseAll(decode(it)) }.orEmpty()
        if (servers.isNotEmpty()) {
            saveCache(cache, fetched!!)
        } else if (cache.exists()) {
            servers = try {
                VlessParser.parseAll(decode(cache.readText()))
            } catch (e: Exception) {
                emptyList()
            }
            Log.i(TAG, "using cached subscription: ${servers.size} servers")
        }

        return (servers + extras()).distinctBy { it.key }
    }

    /** Why the last download failed ("" when it worked). */
    @Volatile
    var lastError: String = ""
        private set

    /** The user's imported links and the links built into the APK. */
    private fun extras(): List<VlessServer> =
        (AppSettings.value.customLinks + Config.FALLBACK_LINKS).mapNotNull { VlessParser.parse(it) }

    /** Servers known without any network access: last cached subscription + built-in links (for the picker). */
    fun loadCached(context: Context): List<VlessServer> {
        val cache = File(context.filesDir, CACHE_FILE)
        val servers = if (cache.exists()) {
            try {
                VlessParser.parseAll(decode(cache.readText()))
            } catch (e: Exception) {
                emptyList()
            }
        } else emptyList()
        return (servers + extras()).distinctBy { it.key }
    }

    private fun download(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = Config.SUB_FETCH_TIMEOUT_MS
            conn.readTimeout = Config.SUB_FETCH_TIMEOUT_MS
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "v2rayNG/1.10 HadiVPN")
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val bytes = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) throw IllegalStateException("subscription too large")
                }
                out.toByteArray()
            }
            return String(bytes, Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    /** Accepts base64 (standard or URL-safe, with or without padding) or a plain list of links. */
    fun decode(body: String): List<String> {
        val trimmed = body.trim()
        val text = if (trimmed.contains("://")) trimmed else (base64(trimmed) ?: trimmed)
        return text.split('\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun base64(s: String): String? {
        val clean = s.filterNot { it.isWhitespace() }.replace('-', '+').replace('_', '/').trimEnd('=')
        if (clean.isEmpty()) return null
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return try {
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun saveCache(file: File, content: String) {
        try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(content)
            if (!tmp.renameTo(file)) tmp.delete()
        } catch (e: Exception) {
            Log.w(TAG, "cannot write cache", e)
        }
    }
}
