package com.fastvpn.app.ui

import java.util.Locale

object Format {
    // Persian digits (and the Persian decimal point) when the app speaks
    // Persian; the figures are formatted in Locale.US first, so that the
    // other languages keep Latin digits.
    fun digits(s: String, locale: Locale = Locale.getDefault()): String {
        if (locale.language != "fa") return s
        val b = StringBuilder(s.length)
        for (c in s) {
            b.append(
                when (c) {
                    in '0'..'9' -> '\u06F0' + (c - '0')
                    '.' -> '\u066B'
                    else -> c
                },
            )
        }
        return b.toString()
    }

    fun number(n: Long): String = digits(n.toString())

    fun ping(ms: Long): String = digits(ms.toString()) + " ms"

    fun speed(bytesPerSec: Long): String = if (bytesPerSec < 0) "—" else bytes(bytesPerSec) + "/s"

    fun bytes(b: Long): String {
        if (b < 1024) return digits("$b B")
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = b / 1024.0
        var i = 0
        while (v >= 1024 && i < units.size - 1) {
            v /= 1024; i++
        }
        return digits(String.format(Locale.US, if (v >= 100) "%.0f %s" else "%.1f %s", v, units[i]))
    }

    fun duration(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return digits(String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60))
    }

    fun date(iso: String): String = iso.take(10)
}
