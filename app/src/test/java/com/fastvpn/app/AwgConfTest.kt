package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AwgConfTest {
    private val conf = """
        [Interface]
        PrivateKey = qK4u0dLgyuXhq0rG5GVWVRlE7kc8qIAHhJ0yNs8p8Hc=
        Address = 10.8.1.2/32
        Jc = 4
        Jmin = 40
        Jmax = 70
        S1 = 15
        S2 = 68
        H1 = 1106457265
        H2 = 249455488
        H3 = 1209847463
        H4 = 1646644382

        [Peer]
        PublicKey = 2gqEwHQ2Gt3B7ijh2r9C2aHFwOx4NgTx3zGhZ8l3iA0=
        AllowedIPs = 0.0.0.0/0
        Endpoint = vpn.example.com:51820
    """.trimIndent()

    @Test
    fun readsAStandardConf() {
        val c = AwgConf.parse(conf)!!
        assertEquals("vpn.example.com:51820", c.endpoint)
        assertTrue(c.obfuscated)
    }

    @Test
    fun plainWireGuardIsAccepted() {
        val plain = conf.lines().filterNot { it.matches(Regex("^(Jc|Jmin|Jmax|S1|S2|H[1-4]) =.*")) }.joinToString("\n")
        assertFalse(AwgConf.parse(plain)!!.obfuscated)
    }

    @Test
    fun refusesBrokenConfs() {
        assertNull(AwgConf.parse(""))
        assertNull(AwgConf.parse("vless://x@y:443"))
        assertNull(AwgConf.parse(conf.replace("Endpoint = vpn.example.com:51820", "")))
        assertNull(AwgConf.parse(conf.replace("Jmin = 40", "Jmin = 90")))
        assertNull(AwgConf.parse(conf.replace(":51820", ":0")))
    }

    @Test
    fun chainRules() {
        val m = ConnectionMode.MASQUE
        val a = ConnectionMode.AWG
        val x = ConnectionMode.XRAY
        assertTrue(ChainRules.valid(listOf(a, x)))
        assertTrue(ChainRules.valid(listOf(m, a, x)))
        assertTrue(ChainRules.valid(listOf(m, ConnectionMode.WARP, a)))
        assertFalse(ChainRules.valid(listOf(x, a)))
        assertFalse(ChainRules.valid(listOf(a, a)))
        assertTrue(a.stream)
    }
}
