package com.fastvpn.app

import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// The last crash of the core, for About (shown, copied or shared by the
// user; never sent anywhere by itself). Two ways in:
//  - the core's own report (core/mobile/crash.go): the Go runtime's fatal
//    output, which the core writes to crash-go.txt and reads back (and
//    removes) at its next start; a copy is kept just before that start;
//  - the end of the core's stderr when it exits without being asked to,
//    from the first panic or fatal error line on (the lines before it may
//    name accounts or addresses, so they are not kept).
// Only the newest one is kept.
object CoreCrash {
    private const val FILE = "core-crash-last.txt"
    private const val GO_REPORT = "crash-go.txt"
    private const val MAX_CHARS = 64 * 1024
    private const val MAX_LINES = 400

    data class Report(val at: Long, val text: String)

    // The stderr lines from the first crash line on.
    class Tail {
        private val lines = ArrayList<String>()
        var crashed = false
            private set

        fun add(line: String) {
            if (!crashed && isCrashLine(line)) crashed = true
            if (crashed && lines.size < MAX_LINES) lines += line
        }

        val text: String get() = lines.joinToString("\n")
    }

    // A Go panic, a fatal runtime error or a signal.
    fun isCrashLine(line: String): Boolean {
        val l = line.trimStart()
        return l.startsWith("panic:") || l.startsWith("fatal error:") || l.startsWith("SIG") ||
            l.startsWith("runtime: ") && l.contains("signal")
    }

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE)

    fun last(context: Context): Report? {
        val f = file(context)
        if (!f.exists()) return null
        val text = runCatching { f.readText() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return Report(f.lastModified(), text)
    }

    fun clear(context: Context) {
        runCatching { file(context).delete() }
    }

    // Before the core starts: its report from the last run, if it left one.
    fun keepGoReport(context: Context, engineDir: File) {
        val f = File(engineDir, GO_REPORT)
        val text = runCatching { if (f.length() > 0) f.readText() else "" }.getOrDefault("")
        if (text.isBlank()) return
        save(context, f.lastModified(), "Go runtime report", text)
    }

    // The core ended by itself with code (or printed a crash before it did).
    fun keepExit(context: Context, code: Int, tail: Tail) {
        val body = if (tail.crashed) tail.text else ""
        save(context, System.currentTimeMillis(), "exit code $code", body.ifBlank { "(the core printed no crash report)" })
    }

    private fun save(context: Context, at: Long, what: String, body: String) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(at))
        val header = buildString {
            append("Fast VPN ").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
            append("Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append("), ")
            append(Build.SUPPORTED_ABIS.firstOrNull().orEmpty()).append('\n')
            append("Core crash: ").append(what).append(", ").append(stamp).append("\n\n")
        }
        // Addresses, e-mails, links with logins and tokens are removed
        // before the report is kept (it can be copied or shared).
        val text = (header + CrashScrub.scrub(body)).take(MAX_CHARS)
        runCatching {
            val f = file(context)
            f.writeText(text)
            f.setLastModified(at)
        }
    }
}

// Removes what could identify the user or their servers from a crash
// report: IP addresses (but loopback), e-mail addresses, proxy links and
// URLs with a login, UUIDs and long tokens. Go stack frames (package
// paths, +0x offsets, goroutine numbers) stay readable.
object CrashScrub {
    private val LINK = Regex("\\b(?:vless|vmess|trojan|ss|ssr|hysteria2?|hy2|tuic|wireguard|socks5?h?|https?)://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val UUID = Regex("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b")
    private val V4 = Regex("(?<![\\d.])(?:(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)(?![\\d.])")
    private val V6 = Regex("(?<![0-9A-Za-z:])(?:[0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F]{0,4}(?![0-9A-Za-z:])")
    private val SECRET = Regex("(?i)\\b(password|passwd|pass|token|secret|key|auth|authorization|cookie|uuid|id)\\s*[=:]\\s*[^\\s,;&]+")
    private val TOKEN = Regex("(?<![A-Za-z0-9_\\-+/=.])[A-Za-z0-9_\\-+/=]{32,}(?![A-Za-z0-9_\\-+/=])")

    fun scrub(text: String): String {
        var t = LINK.replace(text) { m -> m.value.substringBefore("://") + "://[link]" }
        t = EMAIL.replace(t, "[email]")
        t = UUID.replace(t, "[id]")
        t = SECRET.replace(t) { m -> m.groupValues[1] + "=[hidden]" }
        t = V4.replace(t) { m -> if (m.value.startsWith("127.") || m.value == "0.0.0.0") m.value else "[ip]" }
        t = V6.replace(t) { m ->
            val v = m.value
            val groups = v.split(':').count { it.isNotEmpty() }
            // "::1" stays; times such as 12:34:56 are not addresses.
            if (v == "::1" || v == "::") v else if ("::" in v || groups >= 5) "[ip]" else v
        }
        t = TOKEN.replace(t) { m -> if (m.value.contains('/') && !m.value.contains('=') ) m.value else "[token]" }
        return t
    }
}
