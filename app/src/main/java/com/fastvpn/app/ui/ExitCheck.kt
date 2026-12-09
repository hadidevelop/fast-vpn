package com.fastvpn.app.ui

// Checks on the address the core reports before Home shows it: the core
// checks too, but nothing odd should reach the screen.
object ExitCheck {
    // A dotted IPv4 address (four numbers 0-255, no leading zeros) or an
    // IPv6 address in its usual text form.
    fun validIp(ip: String): Boolean {
        if (ip.isEmpty() || ip.length > 45) return false
        return if (':' in ip) validV6(ip) else validV4(ip)
    }

    private fun validV4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        return parts.all { p ->
            p.isNotEmpty() && p.length <= 3 && p.all { it in '0'..'9' } && (p.length == 1 || p[0] != '0') && p.toInt() <= 255
        }
    }

    private fun validV6(ip: String): Boolean {
        if (ip.count { it == ':' } < 2) return false
        if (ip.indexOf("::") != ip.lastIndexOf("::")) return false
        // An IPv4 tail (::ffff:1.2.3.4) is allowed.
        val tail = ip.substringAfterLast(':')
        val head = if ('.' in tail) {
            if (!validV4(tail)) return false
            ip.substringBeforeLast(':')
        } else {
            ip
        }
        val groups = head.split(':')
        if (groups.size > 8) return false
        val hasGap = "::" in ip
        val filled = groups.count { it.isNotEmpty() } + if ('.' in tail) 2 else 0
        if (!hasGap && filled != 8) return false
        if (hasGap && filled > 7) return false
        return groups.all { g -> g.length <= 4 && g.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } }
    }

    // A two-letter country code in upper case, else "".
    fun country(code: String): String {
        val c = code.trim().uppercase(java.util.Locale.US)
        return if (c.length == 2 && c.all { it in 'A'..'Z' }) c else ""
    }

    // A short plain city name, else "".
    fun city(name: String): String {
        val c = name.trim()
        if (c.isEmpty() || c.length > 48) return ""
        return if (c.all { it.isLetter() || it == ' ' || it == '-' || it == '\'' || it == '.' || it == ',' || it == '(' || it == ')' || Character.getType(it) == Character.NON_SPACING_MARK.toInt() }) c else ""
    }
}
