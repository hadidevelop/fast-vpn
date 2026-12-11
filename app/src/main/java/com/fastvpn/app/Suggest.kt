package com.fastvpn.app

// What to offer after a mode failed to connect: "MASQUE didn't connect on
// Irancell. Try Xray?". The next method is the first in a fixed order
// (what works most often in Iran first) that is set up, in this build,
// and has not failed on this network already. Plain Kotlin, so the JVM
// tests cover it.
object Suggest {
    data class Can(
        val xray: Boolean,
        val psiphon: Boolean,
        val tor: Boolean,
        val firefoxAccount: Boolean,
    )

    fun next(failed: ConnectionMode?, tried: Set<ConnectionMode>, s: SettingsSnapshot, can: Can): ConnectionMode? {
        if (failed == null) return null
        val skip = tried + failed
        // Auto already went through every tunnel it has: what is left is
        // Firefox (when Auto had no account), and Direct, which needs no
        // server at all.
        val order = if (failed == ConnectionMode.AUTO) {
            listOfNotNull(
                ConnectionMode.FIREFOX.takeIf { can.firefoxAccount },
                ConnectionMode.DIRECT.takeIf { can.xray },
            )
        } else {
            listOfNotNull(
                ConnectionMode.MASQUE,
                ConnectionMode.XRAY.takeIf { can.xray && s.xrayConfigs.isNotEmpty() },
                ConnectionMode.PSIPHON.takeIf { can.psiphon },
                ConnectionMode.FIREFOX.takeIf { can.firefoxAccount },
                ConnectionMode.AUTO,
                ConnectionMode.TOR.takeIf { can.tor },
                ConnectionMode.DNSTT.takeIf { s.dnsttConfigured },
                ConnectionMode.SSH.takeIf { s.sshConfigured },
                ConnectionMode.AWG.takeIf { s.awgConfigured },
                ConnectionMode.DIRECT.takeIf { can.xray },
            )
        }
        // WARP and MASQUE are one entry (Cloudflare): one failing does not
        // rule the other out.
        return order.firstOrNull { it !in skip }
    }
}
