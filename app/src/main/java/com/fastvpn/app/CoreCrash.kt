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
        val text = (header + body).take(MAX_CHARS)
        runCatching {
            val f = file(context)
            f.writeText(text)
            f.setLastModified(at)
        }
    }
}
