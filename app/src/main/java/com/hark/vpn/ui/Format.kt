package com.hark.vpn.ui

import java.util.Locale

object Format {
    /** 1.2 MB/s style; digits become Persian through the Vazirmatn FD font. */
    fun speed(bytesPerSec: Long): String = if (bytesPerSec < 0) "—" else bytes(bytesPerSec) + "/s"

    fun bytes(b: Long): String {
        if (b < 1024) return "$b B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = b / 1024.0
        var i = 0
        while (v >= 1024 && i < units.size - 1) {
            v /= 1024; i++
        }
        return String.format(Locale.US, if (v >= 100) "%.0f %s" else "%.1f %s", v, units[i])
    }

    fun duration(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
    }

    /** Regional-indicator flag for a two-letter country code; a globe otherwise. */
    fun flag(code: String): String {
        if (code.length != 2 || !code.all { it.isLetter() }) return "🌐"
        val c = code.uppercase(Locale.US)
        return String(Character.toChars(0x1F1E6 + (c[0] - 'A'))) + String(Character.toChars(0x1F1E6 + (c[1] - 'A')))
    }

    /** Best-effort country flag from a server name such as "🇩🇪 Germany" or "DE-1". */
    fun guessFlag(name: String): String {
        val cps = name.codePoints().toArray()
        if (cps.size >= 2 && cps[0] in 0x1F1E6..0x1F1FF && cps[1] in 0x1F1E6..0x1F1FF) return String(cps, 0, 2)
        return "⚡"
    }

    /** Persian month/day text is overkill here: ISO date is enough. */
    fun date(iso: String): String = iso.take(10)
}
